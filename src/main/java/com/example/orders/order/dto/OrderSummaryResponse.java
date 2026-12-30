package com.example.orders.order.dto;

import com.example.orders.order.OrderStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Item da listagem paginada de pedidos (sem os itens do pedido). */
public record OrderSummaryResponse(
        UUID id,
        UUID customerId,
        OrderStatus status,
        String region,
        BigDecimal totalAmount,
        String rejectionReason,
        Instant createdAt,
        Instant updatedAt,
        Instant confirmedAt) {
}
