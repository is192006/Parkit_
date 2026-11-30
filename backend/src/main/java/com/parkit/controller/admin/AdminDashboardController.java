package com.parkit.controller.admin;

import com.parkit.dto.response.DashboardResponse;
import com.parkit.service.ReportService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Admin dashboard tiles. ADMIN only, read-only. */
@RestController
@RequestMapping("/api/admin/dashboard")
public class AdminDashboardController {

    private final ReportService reportService;

    public AdminDashboardController(ReportService reportService) {
        this.reportService = reportService;
    }

    @GetMapping
    public DashboardResponse dashboard() {
        return reportService.dashboard();
    }
}
