package com.parkit.dto.response;

import com.parkit.domain.entity.AuditLog;
import java.time.Instant;
import java.util.Map;

/** One audit entry for the admin viewer (FR-59). Actor fields are null for SYSTEM entries. */
public record AuditLogResponse(Long id, Instant createdAt, String actorType, Long actorUserId, String actorName,
                               String actorEmail, String action, String entityType, Long entityId,
                               Map<String, Object> details) {

    public static AuditLogResponse from(AuditLog log) {
        var actor = log.getActor();
        return new AuditLogResponse(log.getId(), log.getCreatedAt(), log.getActorType().name(),
                actor == null ? null : actor.getId(), actor == null ? null : actor.getName(),
                actor == null ? null : actor.getEmail(), log.getAction(), log.getEntityType(), log.getEntityId(),
                log.getDetails());
    }
}
