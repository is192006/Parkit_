package com.parkit.service;

import com.parkit.config.PolicyProperties;
import com.parkit.domain.policy.ReportPeriod;
import com.parkit.dto.response.DashboardResponse;
import com.parkit.dto.response.OccupancyReportResponse;
import com.parkit.dto.response.OccupancyReportResponse.CategoryOccupancy;
import com.parkit.dto.response.OccupancyReportResponse.OccupiedSlot;
import com.parkit.dto.response.OccupancyReportResponse.Overstayer;
import com.parkit.dto.response.RevenueReportResponse;
import com.parkit.dto.response.RevenueReportResponse.Amount;
import com.parkit.repository.ReportRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Occupancy, revenue and dashboard (BR-24, BR-25, FR-56 to FR-58). Each public method runs in one
 * read-only REPEATABLE READ transaction, so all of its figures come from a single snapshot.
 * Time-based rules are evaluated against the injected clock, never by trusting the scheduler.
 */
@Service
public class ReportService {

    private static final List<String> CATEGORIES = List.of("CAR", "BIKE");

    private final ReportRepository reports;
    private final FacilityService facilityService;
    private final PolicyProperties policy;
    private final Clock clock;

    public ReportService(ReportRepository reports, FacilityService facilityService, PolicyProperties policy,
                         Clock clock) {
        this.reports = reports;
        this.facilityService = facilityService;
        this.policy = policy;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public OccupancyReportResponse occupancy() {
        return occupancyAt(Instant.now(clock));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RevenueReportResponse revenue(LocalDate from, LocalDate to) {
        return revenueFor(ReportPeriod.of(from, to, facilityService.getZoneId()));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DashboardResponse dashboard() {
        Instant now = Instant.now(clock);
        ZoneId zone = facilityService.getZoneId();
        ReportPeriod today = ReportPeriod.day(now, zone);
        OccupancyReportResponse occupancy = occupancyAt(now);
        return new DashboardResponse(now, today.from(), occupancy.total(),
                reports.expectedArrivals(today.start(), today.end(), now.minus(policy.lateArrivalGrace())),
                occupancy.overstaying().size(), reports.outstandingOverstay(), reports.outstandingFailedRefunds(),
                reports.activeReassignmentWaits(now), reports.resolvedWaitsNotCheckedIn(now),
                revenueFor(today).netRevenue());
    }

    // ============================================================ internals

    private OccupancyReportResponse occupancyAt(Instant now) {
        Map<String, long[]> capacity = new LinkedHashMap<>(); // total, inactive, blocked, capacity
        for (String c : CATEGORIES) {
            capacity.put(c, new long[4]);
        }
        for (Map<String, Object> row : reports.capacityByCategory(now)) {
            capacity.put((String) row.get("category"), new long[] {num(row, "total"), num(row, "inactive"),
                    num(row, "blocked"), num(row, "capacity")});
        }

        List<OccupiedSlot> occupied = new ArrayList<>();
        List<Overstayer> overstaying = new ArrayList<>();
        Map<String, Set<Long>> occupiedByCategory = new LinkedHashMap<>();
        for (Map<String, Object> row : reports.occupiedSlots(now)) {
            Long slotId = num(row, "slot_id");
            String category = (String) row.get("category");
            Instant end = ((Timestamp) row.get("scheduled_end")).toInstant();
            boolean over = !end.isAfter(now);
            occupiedByCategory.computeIfAbsent(category, k -> new HashSet<>()).add(slotId);
            occupied.add(new OccupiedSlot(slotId, (String) row.get("slot_number"), category,
                    (String) row.get("booking_reference"), (String) row.get("registration_number"),
                    Boolean.TRUE.equals(row.get("outside_capacity")), over));
            if (over) {
                overstaying.add(new Overstayer((String) row.get("booking_reference"), slotId,
                        (String) row.get("slot_number"), (String) row.get("registration_number"), end,
                        Duration.between(end, now).toMinutes()));
            }
        }

        List<CategoryOccupancy> categories = new ArrayList<>();
        long[] sum = new long[5];
        for (Map.Entry<String, long[]> e : capacity.entrySet()) {
            long[] v = e.getValue();
            long occ = occupiedByCategory.getOrDefault(e.getKey(), Set.of()).size();
            categories.add(category(e.getKey(), v[0], v[1], v[2], v[3], occ));
            for (int i = 0; i < 4; i++) {
                sum[i] += v[i];
            }
            sum[4] += occ;
        }
        return new OccupancyReportResponse(now, category("ALL", sum[0], sum[1], sum[2], sum[3], sum[4]),
                categories, occupied, overstaying);
    }

    private RevenueReportResponse revenueFor(ReportPeriod p) {
        Amount booking = reports.successfulPayments("BOOKING", p.start(), p.end());
        Amount overstay = reports.successfulPayments("OVERSTAY", p.start(), p.end());
        Amount refunds = reports.successfulRefunds(p.start(), p.end());
        BigDecimal net = booking.amount().add(overstay.amount()).subtract(refunds.amount());
        return new RevenueReportResponse(p.from(), p.to(), booking, overstay, refunds, net,
                reports.pendingPayments(p.start(), p.end()), reports.failedPayments(p.start(), p.end()),
                reports.outstandingFailedRefunds());
    }

    private static CategoryOccupancy category(String name, long total, long inactive, long blocked, long capacity,
                                              long occupied) {
        BigDecimal percent = capacity == 0 ? null
                : BigDecimal.valueOf(occupied * 100L).divide(BigDecimal.valueOf(capacity), 1, RoundingMode.HALF_UP);
        return new CategoryOccupancy(name, total, inactive, blocked, capacity, occupied, percent);
    }

    private static long num(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }
}
