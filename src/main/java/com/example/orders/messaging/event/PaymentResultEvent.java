package com.example.orders.messaging.event;

import java.time.Instant;
import java.util.UUID;

/**
 * Resultado do pagamento publicado no Kafka: eventType é payment.approved ou
 * payment.declined; status é APPROVED ou DECLINED.
 */
public record PaymentResultEvent(
        String eventType,
        UUID eventId,
        UUID orderId,
        UUID paymentId,
        String status,
        String reason,
        Instant occurredAt) {

    public static final String APPROVED_EVENT = "payment.approved";
    public static final String DECLINED_EVENT = "payment.declined";

    public static PaymentResultEvent approved(UUID eventId, UUID orderId, UUID paymentId, Instant occurredAt) {
        return new PaymentResultEvent(APPROVED_EVENT, eventId, orderId, paymentId, "APPROVED", null, occurredAt);
    }

    public static PaymentResultEvent declined(UUID eventId, UUID orderId, UUID paymentId, String reason, Instant occurredAt) {
        return new PaymentResultEvent(DECLINED_EVENT, eventId, orderId, paymentId, "DECLINED", reason, occurredAt);
    }
}
