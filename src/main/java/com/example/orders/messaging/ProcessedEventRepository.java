package com.example.orders.messaging;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.time.Instant;
import java.util.UUID;

/**
 * Registro persistente de eventos já processados por consumidor.
 *
 * <p>A inserção usa {@code ON CONFLICT DO NOTHING} na chave primária
 * {@code (event_id, consumer_name)}. O método NÃO abre transação própria de
 * propósito: ele precisa participar da MESMA transação da regra de negócio.
 * Se a regra falhar e a transação sofrer rollback, o registro também some e o
 * evento pode ser reprocessado; se a transação fizer commit, o registro e o
 * efeito de negócio são atômicos.
 */
@ApplicationScoped
public class ProcessedEventRepository {

    private final EntityManager entityManager;

    @Inject
    public ProcessedEventRepository(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /**
     * Tenta registrar o evento como processado.
     *
     * @return {@code true} se este é o primeiro processamento (linha inserida);
     *         {@code false} se o evento já tinha sido processado por este consumidor
     */
    public boolean tryMarkProcessed(UUID eventId, String consumerName, Instant now) {
        int inserted = entityManager.createNativeQuery("""
                        INSERT INTO processed_events (event_id, consumer_name, processed_at)
                        VALUES (:eventId, :consumerName, :now)
                        ON CONFLICT (event_id, consumer_name) DO NOTHING
                        """)
                .setParameter("eventId", eventId)
                .setParameter("consumerName", consumerName)
                .setParameter("now", now)
                .executeUpdate();
        return inserted == 1;
    }
}
