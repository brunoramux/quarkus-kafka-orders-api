package com.example.orders.notification;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Enfileira e-mails de notificação na mesma transação do evento de negócio
 * (padrão outbox interno). O envio é feito depois por {@link EmailOutboxDispatcher}.
 */
@ApplicationScoped
public class EmailOutboxWriter {

    private final EntityManager entityManager;
    private final Clock clock;

    @Inject
    public EmailOutboxWriter(EntityManager entityManager, Clock clock) {
        this.entityManager = entityManager;
        this.clock = clock;
    }

    public void enqueue(String toEmail, String subject, String body) {
        Instant now = clock.instant();
        entityManager.createNativeQuery("""
                        INSERT INTO email_outbox
                            (id, to_email, subject, body, status, attempts, available_at, created_at)
                        VALUES
                            (:id, :to, :subject, :body, 'PENDING', 0, :now, :now)
                        """)
                .setParameter("id", UUID.randomUUID())
                .setParameter("to", toEmail)
                .setParameter("subject", truncate(subject, 200))
                .setParameter("body", body)
                .setParameter("now", now)
                .executeUpdate();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
