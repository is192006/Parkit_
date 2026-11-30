package com.parkit.service;

import com.parkit.domain.entity.AuditLog;
import com.parkit.domain.enums.ActorType;
import com.parkit.domain.policy.ReportPeriod;
import com.parkit.dto.response.AuditLogResponse;
import com.parkit.dto.response.PageResponse;
import com.parkit.exception.InvalidRequestException;
import com.parkit.repository.AuditLogRepository;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only admin audit-log viewer (FR-59, BR-27). Always newest first ({@code created_at DESC,
 * log_id DESC}); clients cannot choose the sort. Viewing is not itself audited.
 */
@Service
public class AuditLogService {

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;

    private static final Sort NEWEST_FIRST = Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"));

    /** All filters are optional; {@code action} and {@code entityType} match exactly. */
    public record Filter(ActorType actorType, Long actorUserId, String entityType, Long entityId, String action,
                         LocalDate from, LocalDate to) {
    }

    private final AuditLogRepository repository;
    private final FacilityService facilityService;

    public AuditLogService(AuditLogRepository repository, FacilityService facilityService) {
        this.repository = repository;
        this.facilityService = facilityService;
    }

    @Transactional(readOnly = true)
    public PageResponse<AuditLogResponse> search(Filter f, int page, int size) {
        if (page < 0) {
            throw new InvalidRequestException("'page' must not be negative.");
        }
        if (size < 1) {
            throw new InvalidRequestException("'size' must be at least 1.");
        }
        Specification<AuditLog> spec = (root, query, cb) -> cb.conjunction();
        if (f.actorType() != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("actorType"), f.actorType()));
        }
        if (f.actorUserId() != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("actor").get("id"), f.actorUserId()));
        }
        if (hasText(f.entityType())) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("entityType"), f.entityType().strip()));
        }
        if (f.entityId() != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("entityId"), f.entityId()));
        }
        if (hasText(f.action())) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("action"), f.action().strip()));
        }
        ZoneId zone = facilityService.getZoneId();
        if (f.from() != null && f.to() != null) {
            ReportPeriod p = ReportPeriod.of(f.from(), f.to(), zone);   // 422 if reversed or > 366 days
            spec = spec.and((root, query, cb) -> cb.and(
                    cb.greaterThanOrEqualTo(root.get("createdAt"), p.start()),
                    cb.lessThan(root.get("createdAt"), p.end())));
        } else if (f.from() != null) {
            var start = f.from().atStartOfDay(zone).toInstant();
            spec = spec.and((root, query, cb) -> cb.greaterThanOrEqualTo(root.get("createdAt"), start));
        } else if (f.to() != null) {
            var end = f.to().plusDays(1).atStartOfDay(zone).toInstant();
            spec = spec.and((root, query, cb) -> cb.lessThan(root.get("createdAt"), end));
        }
        PageRequest pageable = PageRequest.of(page, Math.min(size, MAX_PAGE_SIZE), NEWEST_FIRST);
        return PageResponse.from(repository.findAll(spec, pageable), AuditLogResponse::from);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
