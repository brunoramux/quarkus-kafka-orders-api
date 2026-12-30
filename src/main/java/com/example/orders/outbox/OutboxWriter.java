package com.example.orders.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.time.Instant;
import java.util.UUID;

/**
 * Grava um evento na tabela Outbox usando o {@link EntityManager} da transação
 * corrente. Não abre transação própria de propósito: a linha do Outbox precisa
 * ser confirmada (ou revertida) junto com a mudança de negócio.
 */
@ApplicationScoped
public class OutboxWriter {

    private final EntityManager entityManager;
    private final ObjectMapper objectMapper;

    @Inject
    public OutboxWriter(EntityManager entityManager, ObjectMapper objectMapper) {
        this.entityManager = entityManager;
        this.objectMapper = objectMapper;
    }

    public void enqueue(UUID id, String aggregateType, String aggregateId, String eventType, Object payload, Instant now) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Falha ao serializar payload do evento " + eventType, e);
        }
        entityManager.createNativeQuery("""
                        INSERT INTO outbox_events
                            (id, aggregate_type, aggregate_id, event_type, payload, status, attempts, available_at, created_at)
                        VALUES
                            (:id, :aggregateType, :aggregateId, :eventType, CAST(:payload AS jsonb), 'PENDING', 0, :now, :now)
                        """)
                .setParameter("id", id)
                .setParameter("aggregateType", aggregateType)
                .setParameter("aggregateId", aggregateId)
                .setParameter("eventType", eventType)
                .setParameter("payload", json)
                .setParameter("now", now)
                .executeUpdate();
    }
}
