package com.example.orders.notification;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class EmailOutboxRepository {

    public record PendingEmail(UUID id, String to, String subject, String body, int attempts) {
    }

    private final EntityManager entityManager;

    @Inject
    public EmailOutboxRepository(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Transactional
    public List<PendingEmail> findPending(Instant now, int limit) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT id, to_email, subject, body, attempts
                        FROM email_outbox
                        WHERE status = 'PENDING' AND available_at <= :now
                        ORDER BY available_at ASC, created_at ASC
                        LIMIT :limit
                        """)
                .setParameter("now", now)
                .setParameter("limit", limit)
                .getResultList();
        return rows.stream()
                .map(r -> new PendingEmail((UUID) r[0], (String) r[1], (String) r[2], (String) r[3],
                        ((Number) r[4]).intValue()))
                .toList();
    }

    @Transactional
    public void markSent(UUID id, Instant now) {
        entityManager.createNativeQuery("""
                        UPDATE email_outbox
                        SET status = 'SENT', attempts = attempts + 1, sent_at = :now, last_error = NULL
                        WHERE id = :id AND status = 'PENDING'
                        """)
                .setParameter("id", id)
                .setParameter("now", now)
                .executeUpdate();
    }

    @Transactional
    public void markFailed(UUID id, String error, Instant nextAvailableAt, boolean definitive) {
        String safeError = error == null ? "Erro desconhecido" : (error.length() > 1000 ? error.substring(0, 1000) : error);
        entityManager.createNativeQuery("""
                        UPDATE email_outbox
                        SET status = :status, attempts = attempts + 1, last_error = :error, available_at = :next
                        WHERE id = :id AND status = 'PENDING'
                        """)
                .setParameter("status", definitive ? "FAILED" : "PENDING")
                .setParameter("error", safeError)
                .setParameter("next", nextAvailableAt)
                .setParameter("id", id)
                .executeUpdate();
    }
}
