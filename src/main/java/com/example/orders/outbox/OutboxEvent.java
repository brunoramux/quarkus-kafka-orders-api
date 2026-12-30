package com.example.orders.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * Evento pendente reivindicado pelo publicador. {@code payload} é o JSON
 * armazenado na coluna {@code payload jsonb} (lido como texto).
 */
public record OutboxEvent(
        UUID id,
        String aggregateType,
        String aggregateId,
        String eventType,
        String payload,
        int attempts,
        Instant createdAt) {
}
