package com.parkit.controller.admin;

import com.parkit.domain.enums.ActorType;
import com.parkit.dto.response.AuditLogResponse;
import com.parkit.dto.response.PageResponse;
import com.parkit.service.AuditLogService;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only audit log viewer (FR-59). ADMIN only; GET is the only mapping. Newest first; any
 * {@code sort} parameter is ignored. Page size defaults to 20 and is capped at 100.
 */
@RestController
@RequestMapping("/api/admin/audit-logs")
public class AdminAuditController {

    private final AuditLogService auditLogService;

    public AdminAuditController(AuditLogService auditLogService) {
        this.auditLogService = auditLogService;
    }

    @GetMapping
    public PageResponse<AuditLogResponse> search(
            @RequestParam(name = "actorType", required = false) ActorType actorType,
            @RequestParam(name = "actorUserId", required = false) Long actorUserId,
            @RequestParam(name = "entityType", required = false) String entityType,
            @RequestParam(name = "entityId", required = false) Long entityId,
            @RequestParam(name = "action", required = false) String action,
            @RequestParam(name = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(name = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "" + AuditLogService.DEFAULT_PAGE_SIZE) int size) {
        return auditLogService.search(
                new AuditLogService.Filter(actorType, actorUserId, entityType, entityId, action, from, to), page, size);
    }
}
