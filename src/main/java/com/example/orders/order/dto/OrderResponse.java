package com.example.orders.order.dto;

import com.example.orders.order.OrderStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        UUID customerId,
        OrderStatus status,
        String region,
        BigDecimal totalAmount,
        String rejectionReason,
        Instant createdAt,
        Instant updatedAt,
        Instant confirmedAt,
        List<OrderItemResponse> items) {
}
