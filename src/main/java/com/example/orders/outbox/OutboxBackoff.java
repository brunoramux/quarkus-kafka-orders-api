package com.example.orders.outbox;

import java.time.Duration;

/**
 * Backoff exponencial com teto para novas tentativas de publicação.
 * A primeira falha (0 tentativas anteriores) espera {@code base}; a segunda,
 * {@code 2 * base}; a terceira, {@code 4 * base}; e assim por diante, até {@code max}.
 */
public final class OutboxBackoff {

    private OutboxBackoff() {
    }

    public static Duration delayForFailure(int previousAttempts, Duration base, Duration max) {
        if (base.isNegative() || max.isNegative()) {
            throw new IllegalArgumentException("Backoff não pode ser negativo");
        }
        // 2^20 já é ordens de grandeza acima de qualquer teto razoável; limitar
        // evita overflow de long em casos extremos.
        int exponent = Math.min(Math.max(previousAttempts, 0), 20);
        Duration delay;
        try {
            delay = base.multipliedBy(1L << exponent);
        } catch (ArithmeticException overflow) {
            return max;
        }
        return delay.compareTo(max) > 0 ? max : delay;
    }
}
