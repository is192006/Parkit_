package com.parkit.repository;

import com.parkit.dto.response.RevenueReportResponse.Amount;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Read-only aggregate queries for reports and the dashboard (BR-24, BR-25, FR-55 to FR-58).
 *
 * <p><b>No double counting:</b> every money total is its own single-table aggregate (never a
 * payment-refund join, which could multiply rows). At most one SUCCESS payment exists per booking
 * and type ({@code ux_one_success_per_type}) and at most one PENDING/SUCCESS refund per payment
 * ({@code ux_one_live_refund}), so retries are never summed twice.
 */
@Repository
public class ReportRepository {

    /** One row per slot category: totals, inactive, blocked-now (ACTIVE only) and operational capacity. */
    private static final String CAPACITY_SQL = """
            SELECT s.vehicle_type AS category,
                   COUNT(*) AS total,
                   COUNT(*) FILTER (WHERE s.operational_status = 'INACTIVE') AS inactive,
                   COUNT(*) FILTER (WHERE s.operational_status = 'ACTIVE' AND x.blocked) AS blocked,
                   COUNT(*) FILTER (WHERE s.operational_status = 'ACTIVE' AND NOT x.blocked) AS capacity
              FROM parking_slots s
             CROSS JOIN LATERAL (SELECT EXISTS (
                     SELECT 1 FROM slot_blocks b
                      WHERE b.slot_id = s.slot_id AND b.cancelled_at IS NULL
                        AND b.start_time <= :now AND b.end_time > :now) AS blocked) x
             GROUP BY s.vehicle_type
            """;

    /** Every CHECKED_IN booking with its slot, whether that slot is outside capacity now, and its vehicle. */
    private static final String OCCUPIED_SQL = """
            SELECT s.slot_id, s.slot_number, s.vehicle_type AS category, b.booking_reference, b.scheduled_end,
                   v.registration_number,
                   (s.operational_status <> 'ACTIVE' OR EXISTS (
                        SELECT 1 FROM slot_blocks k
                         WHERE k.slot_id = s.slot_id AND k.cancelled_at IS NULL
                           AND k.start_time <= :now AND k.end_time > :now)) AS outside_capacity
              FROM bookings b
              JOIN parking_slots s ON s.slot_id = b.slot_id
              JOIN vehicles v ON v.vehicle_id = b.vehicle_id
             WHERE b.booking_status = 'CHECKED_IN'
             ORDER BY s.sort_order, b.booking_id
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public ReportRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> capacityByCategory(Instant now) {
        return jdbc.queryForList(CAPACITY_SQL, Map.of("now", ts(now)));
    }

    public List<Map<String, Object>> occupiedSlots(Instant now) {
        return jdbc.queryForList(OCCUPIED_SQL, Map.of("now", ts(now)));
    }

    /** SUCCESS payments of one type completed in {@code [start, end)}. */
    public Amount successfulPayments(String paymentType, Instant start, Instant end) {
        return amount("""
                SELECT COUNT(*) AS n, COALESCE(SUM(amount), 0) AS total FROM payments
                 WHERE payment_status = 'SUCCESS' AND payment_type = :type
                   AND completed_at >= :start AND completed_at < :end""",
                range(start, end).addValue("type", paymentType));
    }

    /** SUCCESS refunds completed in {@code [start, end)}, whatever the period of the refunded payment. */
    public Amount successfulRefunds(Instant start, Instant end) {
        return amount("""
                SELECT COUNT(*) AS n, COALESCE(SUM(amount), 0) AS total FROM refunds
                 WHERE refund_status = 'SUCCESS' AND completed_at >= :start AND completed_at < :end""",
                range(start, end));
    }

    /** PENDING payments created in {@code [start, end)} (they have no completed_at). */
    public Amount pendingPayments(Instant start, Instant end) {
        return amount("""
                SELECT COUNT(*) AS n, COALESCE(SUM(amount), 0) AS total FROM payments
                 WHERE payment_status = 'PENDING' AND created_at >= :start AND created_at < :end""",
                range(start, end));
    }

    /** FAILED payments completed in {@code [start, end)}. */
    public Amount failedPayments(Instant start, Instant end) {
        return amount("""
                SELECT COUNT(*) AS n, COALESCE(SUM(amount), 0) AS total FROM payments
                 WHERE payment_status = 'FAILED' AND completed_at >= :start AND completed_at < :end""",
                range(start, end));
    }

    /**
     * Payments with at least one FAILED refund and no PENDING/SUCCESS refund, i.e. whose latest
     * refund failed and which await an admin retry. Counted once per payment; current position.
     * The amount is the payment amount (refunds are always full, BR-15).
     */
    public Amount outstandingFailedRefunds() {
        return amount("""
                SELECT COUNT(*) AS n, COALESCE(SUM(p.amount), 0) AS total FROM payments p
                 WHERE EXISTS (SELECT 1 FROM refunds r WHERE r.payment_id = p.payment_id AND r.refund_status = 'FAILED')
                   AND NOT EXISTS (SELECT 1 FROM refunds r WHERE r.payment_id = p.payment_id
                                     AND r.refund_status IN ('PENDING', 'SUCCESS'))""",
                new MapSqlParameterSource());
    }

    /** PENDING OVERSTAY payments awaiting counter collection (current position). */
    public Amount outstandingOverstay() {
        return amount("""
                SELECT COUNT(*) AS n, COALESCE(SUM(amount), 0) AS total FROM payments
                 WHERE payment_status = 'PENDING' AND payment_type = 'OVERSTAY'""", new MapSqlParameterSource());
    }

    /**
     * CONFIRMED bookings starting in {@code [start, end)} without any reassignment wait (customers in a
     * wait have already arrived) whose late-arrival deadline {@code scheduled_start + grace} is after now,
     * evaluated against the clock rather than the no-show sweep (BR-16).
     */
    public long expectedArrivals(Instant start, Instant end, Instant lateBefore) {
        return count("""
                SELECT COUNT(*) FROM bookings
                 WHERE booking_status = 'CONFIRMED' AND reassignment_wait_until IS NULL
                   AND scheduled_start >= :start AND scheduled_start < :end AND scheduled_start > :lateBefore""",
                range(start, end).addValue("lateBefore", ts(lateBefore)));
    }

    /** CONFIRMED bookings whose reassignment wait is still running (BR-26). */
    public long activeReassignmentWaits(Instant now) {
        return count("""
                SELECT COUNT(*) FROM bookings
                 WHERE booking_status = 'CONFIRMED' AND reassignment_wait_until > :now""",
                new MapSqlParameterSource("now", ts(now)));
    }

    /** CONFIRMED bookings whose wait was resolved with a slot and whose scheduled end has not passed (BR-26). */
    public long resolvedWaitsNotCheckedIn(Instant now) {
        return count("""
                SELECT COUNT(*) FROM bookings
                 WHERE booking_status = 'CONFIRMED' AND wait_resolved_at IS NOT NULL AND scheduled_end > :now""",
                new MapSqlParameterSource("now", ts(now)));
    }

    // ============================================================ internals

    private Amount amount(String sql, MapSqlParameterSource params) {
        return jdbc.queryForObject(sql, params, (rs, i) ->
                new Amount(rs.getLong("n"), rs.getBigDecimal("total").setScale(2)));
    }

    private long count(String sql, MapSqlParameterSource params) {
        Long n = jdbc.queryForObject(sql, params, Long.class);
        return n == null ? 0 : n;
    }

    private static MapSqlParameterSource range(Instant start, Instant end) {
        return new MapSqlParameterSource("start", ts(start)).addValue("end", ts(end));
    }

    private static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

}
