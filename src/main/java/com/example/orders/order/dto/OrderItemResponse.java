package com.example.orders.order.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record OrderItemResponse(UUID productId, BigDecimal unitPrice, int quantity, BigDecimal lineTotal) {
}
