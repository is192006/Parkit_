package com.parkit.controller.admin;

import com.parkit.dto.response.OccupancyReportResponse;
import com.parkit.dto.response.RevenueReportResponse;
import com.parkit.service.ReportService;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Occupancy and revenue reports (FR-56 to FR-58, BR-24, BR-25). ADMIN only, read-only. */
@RestController
@RequestMapping("/api/admin/reports")
public class AdminReportController {

    private final ReportService reportService;

    public AdminReportController(ReportService reportService) {
        this.reportService = reportService;
    }

    @GetMapping("/occupancy")
    public OccupancyReportResponse occupancy() {
        return reportService.occupancy();
    }

    /** {@code from}/{@code to}: facility-local dates, inclusive, at most 366 days (422 otherwise). */
    @GetMapping("/revenue")
    public RevenueReportResponse revenue(
            @RequestParam("from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam("to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return reportService.revenue(from, to);
    }
}
