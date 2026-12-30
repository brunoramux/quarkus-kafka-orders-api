package com.example.orders.outbox;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OutboxBackoffTest {

    private static final Duration BASE = Duration.ofSeconds(1);
    private static final Duration MAX = Duration.ofSeconds(10);

    @Test
    void primeiraFalhaUsaBackoffBase() {
        assertEquals(Duration.ofSeconds(1), OutboxBackoff.delayForFailure(0, BASE, MAX));
    }

    @Test
    void backoffCresceExponencialmente() {
        assertEquals(Duration.ofSeconds(1), OutboxBackoff.delayForFailure(0, BASE, MAX));
        assertEquals(Duration.ofSeconds(2), OutboxBackoff.delayForFailure(1, BASE, MAX));
        assertEquals(Duration.ofSeconds(4), OutboxBackoff.delayForFailure(2, BASE, MAX));
        assertEquals(Duration.ofSeconds(8), OutboxBackoff.delayForFailure(3, BASE, MAX));
    }

    @Test
    void backoffRespeitaOTeto() {
        assertEquals(Duration.ofSeconds(10), OutboxBackoff.delayForFailure(4, BASE, MAX));
        assertEquals(Duration.ofSeconds(10), OutboxBackoff.delayForFailure(5, BASE, MAX));
        assertEquals(Duration.ofSeconds(10), OutboxBackoff.delayForFailure(1_000_000, BASE, MAX));
        assertEquals(Duration.ofSeconds(5), OutboxBackoff.delayForFailure(100, Duration.ofSeconds(5), Duration.ofSeconds(5)));
    }

    @Test
    void tentativasNegativasSaoTratadasComoZero() {
        assertEquals(Duration.ofSeconds(1), OutboxBackoff.delayForFailure(-3, BASE, MAX));
    }

    @Test
    void backoffNegativoERejeitado() {
        assertThrows(IllegalArgumentException.class,
                () -> OutboxBackoff.delayForFailure(0, Duration.ofSeconds(-1), MAX));
        assertThrows(IllegalArgumentException.class,
                () -> OutboxBackoff.delayForFailure(0, BASE, Duration.ofSeconds(-1)));
    }
}
