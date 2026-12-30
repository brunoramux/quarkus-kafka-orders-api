package com.example.orders.audit;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Map;

/**
 * Fachada de auditoria: delega para {@link AuditWriter}, que grava em transação
 * própria (REQUIRES_NEW). Assim eventos de falha (ex.: login inválido) são
 * persistidos mesmo quando o fluxo principal lança exceção.
 */
@ApplicationScoped
public class AuditService {

    private static final Logger LOG = Logger.getLogger(AuditService.class);

    private final AuditWriter writer;

    @Inject
    public AuditService(AuditWriter writer) {
        this.writer = writer;
    }

    public void record(String actorType, String actorId, String action, String targetType,
                       String targetId, String ipAddress, Map<String, Object> metadata) {
        try {
            writer.write(actorType, actorId, action, targetType, targetId, ipAddress, metadata);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Falha ao registrar evento de auditoria action=%s", action);
        }
    }
}
