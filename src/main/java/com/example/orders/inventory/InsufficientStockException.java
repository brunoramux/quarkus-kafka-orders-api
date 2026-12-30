package com.example.orders.inventory;

import com.example.orders.common.error.ConflictException;

import java.util.UUID;

/** 409 Conflict: não há saldo suficiente para atender à quantidade solicitada. */
public class InsufficientStockException extends ConflictException {

    private final UUID productId;
    private final int requested;
    private final int available;

    public InsufficientStockException(UUID productId, int requested, int available) {
        super("INSUFFICIENT_STOCK",
                "Estoque insuficiente para o produto %s: solicitado %d, disponível %d."
                        .formatted(productId, requested, available));
        this.productId = productId;
        this.requested = requested;
        this.available = available;
    }

    public UUID getProductId() {
        return productId;
    }

    public int getRequested() {
        return requested;
    }

    public int getAvailable() {
        return available;
    }
}
