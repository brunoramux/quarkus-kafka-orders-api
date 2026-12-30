package com.example.orders.order.event;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Evento {@code order.created}. {@code eventId} é o ID da linha no Outbox e é
 * a chave de idempotência do consumidor. Campos desconhecidos são ignorados
 * para permitir evolução compatível do contrato.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderCreatedEvent(
        UUID eventId,
        UUID orderId,
        String region,
        BigDecimal totalAmount,
        List<OrderCreatedItem> items,
        Instant occurredAt) {

    public static final String EVENT_TYPE = "order.created";
    public static final String AGGREGATE_TYPE = "Order";
}
