package com.example.orders.messaging.event;

import java.time.Instant;
import java.util.UUID;

/** Evento payment.cancel-requested: pedido cancelado/estornado antes da confirmação do pagamento. */
public record PaymentCancelRequestedEvent(
        String eventType,
        UUID eventId,
        UUID orderId,
        String reason,
        Instant occurredAt) {

    public static final String EVENT_TYPE = "payment.cancel-requested";

    public static PaymentCancelRequestedEvent create(UUID eventId, UUID orderId, String reason, Instant occurredAt) {
        return new PaymentCancelRequestedEvent(EVENT_TYPE, eventId, orderId, reason, occurredAt);
    }
}
