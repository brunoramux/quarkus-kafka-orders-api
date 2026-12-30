package com.example.orders.order.dto;

import com.example.orders.order.OrderStatus;

import java.time.Instant;

public record OrderHistoryResponse(OrderStatus fromStatus, OrderStatus toStatus, String reason,
                                   String changedBy, Instant changedAt) {
}
