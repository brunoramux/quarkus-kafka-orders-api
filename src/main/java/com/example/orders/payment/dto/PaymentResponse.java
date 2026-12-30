package com.example.orders.payment.dto;

import com.example.orders.payment.PaymentStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentResponse(
        UUID id,
        UUID orderId,
        BigDecimal amount,
        PaymentStatus status,
        String provider,
        String gatewayTransactionId,
        String failureReason,
        Instant createdAt,
        Instant updatedAt,
        Instant processedAt) {
}
