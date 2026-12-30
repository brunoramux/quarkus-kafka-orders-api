package com.example.orders.inventory.dto;

import com.example.orders.inventory.MovementType;

import java.time.Instant;
import java.util.UUID;

public record StockMovementResponse(Long id, UUID productId, MovementType movementType,
                                    int quantity, UUID orderId, String note, Instant createdAt) {
}
