package com.example.orders.reporting.dto;

import java.math.BigDecimal;
import java.util.UUID;

/** Produto mais vendido em um período (apenas pedidos CONFIRMED). */
public record TopProductReport(
        UUID productId,
        String productName,
        long quantitySold,
        BigDecimal revenue) {
}
