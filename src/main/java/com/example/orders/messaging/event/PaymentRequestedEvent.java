package com.example.orders.messaging.event;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Evento payment.requested: reserva feita, pedido em PAYMENT_PENDING aguardando cobrança. */
public record PaymentRequestedEvent(
        String eventType,
        UUID eventId,
        UUID orderId,
        UUID customerId,
        String customerEmail,
        BigDecimal amount,
        Instant occurredAt) {

    public static final String EVENT_TYPE = "payment.requested";

    public static PaymentRequestedEvent create(UUID eventId, UUID orderId, UUID customerId, String customerEmail,
                                               BigDecimal amount, Instant occurredAt) {
        return new PaymentRequestedEvent(EVENT_TYPE, eventId, orderId, customerId, customerEmail, amount, occurredAt);
    }
}
