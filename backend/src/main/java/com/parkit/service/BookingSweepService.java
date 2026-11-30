package com.parkit.service;

import com.parkit.config.PolicyProperties;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Scheduler sweeps for no-shows and reassignment waits (BR-16, BR-26). Correctness never
 * depends on them: check-in applies the same rules lazily against the clock.
 *
 * <ul>
 *   <li>{@link #markNoShows}: one conditional bulk UPDATE for bookings that never had a
 *       reassignment wait, so a valid or unresolved wait can never be turned into NO_SHOW.</li>
 *   <li>{@link #expireWaits}: resolves each expired, unresolved wait exactly once, one
 *       transaction per booking, via {@link CheckInOutService#resolveExpiredWait} (category slot
 *       locks, then the booking lock, then a re-check): cancel and refund if no slot is free,
 *       otherwise keep CONFIRMED and set {@code wait_resolved_at}.</li>
 *   <li>{@link #markNoShowsAfterResolvedWait}: one conditional bulk UPDATE turning bookings whose
 *       wait was resolved with a slot, and whose scheduled end has passed, into NO_SHOW (no refund).</li>
 * </ul>
 * The WHERE clauses of the bulk UPDATEs are re-checked by PostgreSQL after waiting for a row lock,
 * so a concurrent check-in (which makes the row CHECKED_IN) always wins and nothing is applied twice.
 */
@Service
public class BookingSweepService {

    private static final Logger log = LoggerFactory.getLogger(BookingSweepService.class);

    private static final String NO_SHOW_SQL = """
            UPDATE bookings
               SET booking_status = 'NO_SHOW', version = version + 1, updated_at = ?
             WHERE booking_status = 'CONFIRMED' AND reassignment_wait_until IS NULL
               AND scheduled_start <= ?
            RETURNING booking_id
            """;

    private static final String NO_SHOW_AFTER_WAIT_SQL = """
            UPDATE bookings
               SET booking_status = 'NO_SHOW', version = version + 1, updated_at = ?
             WHERE booking_status = 'CONFIRMED' AND wait_resolved_at IS NOT NULL
               AND scheduled_end <= ?
            RETURNING booking_id, booking_reference, reassignment_wait_until, wait_resolved_at
            """;

    private final JdbcTemplate jdbcTemplate;
    private final AuditService auditService;
    private final CheckInOutService checkInOutService;
    private final com.parkit.repository.BookingRepository bookingRepository;
    private final PolicyProperties policy;
    private final Clock clock;

    public BookingSweepService(JdbcTemplate jdbcTemplate, AuditService auditService,
                               CheckInOutService checkInOutService,
                               com.parkit.repository.BookingRepository bookingRepository,
                               PolicyProperties policy, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.auditService = auditService;
        this.checkInOutService = checkInOutService;
        this.bookingRepository = bookingRepository;
        this.policy = policy;
        this.clock = clock;
    }

    /** @return number of bookings marked NO_SHOW (those with {@code start + grace <= now}) */
    @Transactional
    public int markNoShows() {
        Instant now = Instant.now(clock);
        Timestamp lateBefore = Timestamp.from(now.minus(policy.lateArrivalGrace()));
        List<Long> ids = jdbcTemplate.queryForList(NO_SHOW_SQL, Long.class, Timestamp.from(now), lateBefore);
        for (Long id : ids) {
            auditService.recordSystemAction(AuditService.NO_SHOW_MARKED, AuditService.ENTITY_BOOKING, id,
                    Map.of("trigger", "SCHEDULER"));
        }
        return ids.size();
    }

    /** @return number of bookings cancelled and refunded because no slot was free when their wait ended */
    public int expireWaits() {
        int cancelled = 0;
        for (Long id : bookingRepository.findIdsWithExpiredWait(Instant.now(clock))) {
            try {
                if (checkInOutService.resolveExpiredWait(id) == CheckInOutService.WaitOutcome.CANCELLED) {
                    cancelled++;
                }
            } catch (RuntimeException ex) {
                log.error("Could not resolve the reassignment wait of booking {}", id, ex); // next run retries
            }
        }
        return cancelled;
    }

    /** @return number of bookings marked NO_SHOW at scheduled end after a wait resolved with a slot */
    @Transactional
    public int markNoShowsAfterResolvedWait() {
        Timestamp now = Timestamp.from(Instant.now(clock));
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(NO_SHOW_AFTER_WAIT_SQL, now, now);
        for (Map<String, Object> row : rows) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("reference", row.get("booking_reference"));
            details.put("trigger", "SCHEDULER");
            details.put("afterReassignmentWait", true);
            details.put("waitUntil", ((Timestamp) row.get("reassignment_wait_until")).toInstant().toString());
            details.put("waitResolvedAt", ((Timestamp) row.get("wait_resolved_at")).toInstant().toString());
            auditService.recordSystemAction(AuditService.NO_SHOW_MARKED, AuditService.ENTITY_BOOKING,
                    ((Number) row.get("booking_id")).longValue(), details);
        }
        return rows.size();
    }
}
