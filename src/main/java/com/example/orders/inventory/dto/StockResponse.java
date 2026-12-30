package com.example.orders.inventory.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Saldo de estoque: {@code quantity} é o saldo físico (on hand),
 * {@code reservedQuantity} é o reservado para pagamentos pendentes e
 * {@code availableQuantity = quantity - reservedQuantity}.
 */
public record StockResponse(UUID productId, int quantity, int reservedQuantity,
                            int availableQuantity, Instant updatedAt) {
}
