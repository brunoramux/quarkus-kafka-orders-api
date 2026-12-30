package com.example.orders.order;

/** Resultado do processamento de payment.approved / payment.declined pelo domínio de pedidos. */
public enum PaymentResultOutcome {
    CONFIRMED,
    REJECTED,
    DUPLICATE,
    IGNORED
}
