package com.example.orders.product.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Representação pública de um produto. Não contém estoque de propósito:
 * o estoque é consultado em {@code GET /api/products/{id}/stock} e é sempre
 * lido da fonte de verdade (PostgreSQL), nunca do cache do catálogo.
 */
public record ProductResponse(
        UUID id,
        String name,
        String description,
        String category,
        BigDecimal price,
        boolean active,
        Instant createdAt,
        Instant updatedAt) {
}
