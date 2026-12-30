package com.example.orders.outbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Acesso à tabela {@code outbox_events} via SQL nativo.
 *
 * <p>Cada operação roda em transação própria e curta ({@code REQUIRES_NEW}):
 * a reivindicação usa {@code FOR UPDATE SKIP LOCKED} e marca os eventos como
 * {@code PROCESSING} com um lease ({@code locked_until}); a publicação no Kafka
 * acontece fora da transação. Assim nenhuma transação de banco fica aberta
 * enquanto se espera o broker.
 */
@ApplicationScoped
public class OutboxRepository {

    private static final int MAX_ERROR_LENGTH = 1000;

    private final EntityManager entityManager;

    @Inject
    public OutboxRepository(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /**
     * Reivindica até {@code batchSize} eventos elegíveis:
     * <ul>
     *   <li>{@code PENDING} com {@code available_at <= now}; ou</li>
     *   <li>{@code PROCESSING} cujo lease expirou ({@code locked_until < now}) —
     *       recuperação após queda do publicador entre a reivindicação e a
     *       confirmação da publicação.</li>
     * </ul>
     * {@code FOR UPDATE SKIP LOCKED} permite que múltiplas instâncias do
     * publicador trabalhem sem disputar as mesmas linhas.
     */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public List<OutboxEvent> claimBatch(Instant now, Instant lockedUntil, int batchSize) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        WITH candidates AS (
                            SELECT id
                            FROM outbox_events
                            WHERE (status = 'PENDING' AND available_at <= :now)
                               OR (status = 'PROCESSING' AND locked_until < :now)
                            ORDER BY available_at ASC, created_at ASC, id ASC
                            LIMIT :batchSize
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE outbox_events o
                        SET status = 'PROCESSING',
                            locked_until = :lockedUntil
                        FROM candidates c
                        WHERE o.id = c.id
                        RETURNING o.id, o.aggregate_type, o.aggregate_id, o.event_type,
                                  o.payload::text, o.attempts, o.created_at
                        """)
                .setParameter("now", now)
                .setParameter("lockedUntil", lockedUntil)
                .setParameter("batchSize", batchSize)
                .getResultList();

        return rows.stream()
                .map(OutboxRepository::mapRow)
                // RETURNING não garante ordem; ordena para publicar de forma determinística.
                .sorted(Comparator.comparing(OutboxEvent::createdAt).thenComparing(OutboxEvent::id))
                .toList();
    }

    /** Confirma a publicação. Só atualiza se o evento ainda estiver em PROCESSING. */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public boolean markPublished(UUID id, Instant now) {
        int updated = entityManager.createNativeQuery("""
                        UPDATE outbox_events
                        SET status = 'PUBLISHED',
                            published_at = :now,
                            locked_until = NULL,
                            last_error = NULL
                        WHERE id = :id AND status = 'PROCESSING'
                        """)
                .setParameter("id", id)
                .setParameter("now", now)
                .executeUpdate();
        return updated == 1;
    }

    /**
     * Devolve o evento para {@code PENDING} com backoff, incrementando
     * {@code attempts} e registrando o último erro (truncado).
     */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public boolean markFailed(UUID id, String error, Instant nextAttemptAt) {
        String safeError = error == null ? "Erro desconhecido" : truncate(error);
        int updated = entityManager.createNativeQuery("""
                        UPDATE outbox_events
                        SET status = 'PENDING',
                            locked_until = NULL,
                            attempts = attempts + 1,
                            last_error = :error,
                            available_at = :nextAttemptAt
                        WHERE id = :id AND status = 'PROCESSING'
                        """)
                .setParameter("id", id)
                .setParameter("error", safeError)
                .setParameter("nextAttemptAt", nextAttemptAt)
                .executeUpdate();
        return updated == 1;
    }

    private static String truncate(String value) {
        return value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH);
    }

    private static OutboxEvent mapRow(Object[] row) {
        return new OutboxEvent(
                asUuid(row[0]),
                (String) row[1],
                (String) row[2],
                (String) row[3],
                (String) row[4],
                ((Number) row[5]).intValue(),
                asInstant(row[6]));
    }

    private static UUID asUuid(Object value) {
        if (value instanceof UUID uuid) {
            return uuid;
        }
        return UUID.fromString(value.toString());
    }

    /**
     * O tipo Java retornado para TIMESTAMPTZ em SQL nativo varia conforme a
     * versão do Hibernate/driver; normalizamos para {@link Instant}.
     */
    private static Instant asInstant(Object value) {
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        if (value instanceof ZonedDateTime zonedDateTime) {
            return zonedDateTime.toInstant();
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime.toInstant(ZoneOffset.UTC);
        }
        throw new IllegalStateException("Tipo temporal inesperado no Outbox: " + value);
    }
}
