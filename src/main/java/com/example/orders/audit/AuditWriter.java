package com.example.orders.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;
import org.jboss.logging.MDC;

import java.time.Clock;
import java.util.Map;

@ApplicationScoped
public class AuditWriter {

    private static final Logger LOG = Logger.getLogger(AuditWriter.class);

    private final EntityManager entityManager;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Inject
    public AuditWriter(EntityManager entityManager, ObjectMapper objectMapper, Clock clock) {
        this.entityManager = entityManager;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public void write(String actorType, String actorId, String action, String targetType,
                      String targetId, String ipAddress, Map<String, Object> metadata) {
        String json = null;
        if (metadata != null && !metadata.isEmpty()) {
            try {
                json = objectMapper.writeValueAsString(metadata);
            } catch (JsonProcessingException e) {
                LOG.warnf("Metadados de auditoria não serializáveis para action=%s", action);
            }
        }
        Object requestId = MDC.get("requestId");
        entityManager.createNativeQuery("""
                        INSERT INTO audit_events
                            (occurred_at, actor_type, actor_id, action, target_type, target_id, ip_address, request_id, metadata)
                        VALUES
                            (:occurredAt, :actorType, :actorId, :action, :targetType, :targetId, :ip, :requestId, CAST(:metadata AS jsonb))
                        """)
                .setParameter("occurredAt", clock.instant())
                .setParameter("actorType", actorType)
                .setParameter("actorId", actorId)
                .setParameter("action", action)
                .setParameter("targetType", targetType)
                .setParameter("targetId", targetId)
                .setParameter("ip", ipAddress)
                .setParameter("requestId", requestId == null ? null : requestId.toString())
                .setParameter("metadata", json)
                .executeUpdate();
    }
}
