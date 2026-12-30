package com.example.orders.inventory;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InventoryItemTest {

    private static final Instant T0 = Instant.parse("2026-01-10T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-01-10T10:05:00Z");

    @Test
    void reservarNaoAlteraSaldoFisicoEConsumirBaixaOsDois() {
        InventoryItem item = InventoryItem.withQuantity(UUID.randomUUID(), 10, T0);
        assertEquals(10, item.available());

        item.reserve(4, T1);
        assertEquals(10, item.getQuantity());
        assertEquals(4, item.getReservedQuantity());
        assertEquals(6, item.available());

        item.consumeReserved(4, T1);
        assertEquals(6, item.getQuantity());
        assertEquals(0, item.getReservedQuantity());
        assertEquals(6, item.available());
    }

    @Test
    void liberarReservaDevolveDisponivelSemAlterarSaldoFisico() {
        InventoryItem item = InventoryItem.withQuantity(UUID.randomUUID(), 10, T0);
        item.reserve(4, T1);
        item.releaseReserved(4, T1);

        assertEquals(10, item.getQuantity());
        assertEquals(0, item.getReservedQuantity());
        assertEquals(10, item.available());
        assertThrows(IllegalStateException.class, () -> item.releaseReserved(1, T1));
    }

    @Test
    void naoPermiteReservarAlemDoDisponivelNemSaldoNegativo() {
        UUID productId = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> InventoryItem.withQuantity(productId, -1, T0));

        InventoryItem item = InventoryItem.withQuantity(productId, 5, T0);
        item.reserve(3, T1);
        assertThrows(IllegalStateException.class, () -> item.reserve(3, T1));
        assertEquals(3, item.getReservedQuantity());

        // Saldo físico não pode ficar abaixo do reservado.
        assertThrows(IllegalArgumentException.class, () -> item.setQuantity(2, T1));
        item.setQuantity(4, T1);
        assertEquals(4, item.getQuantity());
        assertEquals(1, item.available());

        assertThrows(IllegalArgumentException.class, () -> item.reserve(0, T1));
        assertThrows(IllegalArgumentException.class, () -> item.consumeReserved(0, T1));
        assertThrows(IllegalArgumentException.class, () -> item.releaseReserved(0, T1));
    }

    @Test
    void naoPermiteConsumirMaisDoQueOReservado() {
        InventoryItem item = InventoryItem.withQuantity(UUID.randomUUID(), 10, T0);
        item.reserve(2, T1);
        assertThrows(IllegalStateException.class, () -> item.consumeReserved(3, T1));
        assertThrows(IllegalArgumentException.class, () -> item.setQuantity(-1, T1));
    }

    @Test
    void resultadoDeReservaIndicaFalhaSemAlterarSaldo() {
        ReservationResult success = ReservationResult.success();
        assertTrue(success.reserved());
        assertEquals(null, success.failedProductId());

        UUID productId = UUID.randomUUID();
        ReservationResult insufficient = ReservationResult.insufficient(productId, 5, 2);
        assertFalse(insufficient.reserved());
        assertEquals(productId, insufficient.failedProductId());
        assertEquals(5, insufficient.requestedQuantity());
        assertEquals(2, insufficient.availableQuantity());
    }
}
