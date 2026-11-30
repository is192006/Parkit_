package com.parkit.dto.response;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Current occupancy (BR-24, FR-56, FR-57).
 *
 * <p>{@code occupied} counts distinct slots holding a CHECKED_IN booking, including slots that are
 * now blocked or INACTIVE (the vehicle is physically there; such slots are listed with
 * {@code outsideCapacity = true}), so {@code occupancyPercent} may exceed 100. It is null when the
 * operational capacity is 0. Slots under maintenance are represented by slot blocks (BR-22).
 */
public record OccupancyReportResponse(Instant generatedAt, CategoryOccupancy total, List<CategoryOccupancy> categories,
                                      List<OccupiedSlot> occupiedSlots, List<Overstayer> overstaying) {

    /**
     * @param totalSlots          every slot of the category
     * @param inactiveSlots       slots with status INACTIVE
     * @param blockedSlots        ACTIVE slots with an uncancelled block covering now
     * @param operationalCapacity ACTIVE slots without such a block
     * @param occupied            distinct slots holding a CHECKED_IN booking
     * @param occupancyPercent    occupied / capacity * 100, one decimal; null if capacity is 0
     */
    public record CategoryOccupancy(String category, long totalSlots, long inactiveSlots, long blockedSlots,
                                    long operationalCapacity, long occupied, BigDecimal occupancyPercent) {
    }

    public record OccupiedSlot(Long slotId, String slotNumber, String category, String bookingReference,
                               String registrationNumber, boolean outsideCapacity, boolean overstaying) {
    }

    /**
     * @param elapsedMinutesOverdue plain wall-clock minutes since the scheduled end; the penalty itself
     *                              is computed from open minutes only at check-out (BR-19)
     */
    public record Overstayer(String bookingReference, Long slotId, String slotNumber, String registrationNumber,
                             Instant scheduledEnd, long elapsedMinutesOverdue) {
    }
}
