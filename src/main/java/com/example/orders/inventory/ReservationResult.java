package com.example.orders.inventory;

import java.util.UUID;

/**
 * Resultado da tentativa de reserva de estoque. Quando {@code reserved} é
 * {@code false}, nenhuma quantidade foi baixada e os campos indicam o primeiro
 * produto (em ordem de UUID) que não tinha saldo suficiente.
 */
public record ReservationResult(boolean reserved, UUID failedProductId, int requestedQuantity, int availableQuantity) {

    public static ReservationResult success() {
        return new ReservationResult(true, null, 0, 0);
    }

    public static ReservationResult insufficient(UUID productId, int requested, int available) {
        return new ReservationResult(false, productId, requested, available);
    }
}
