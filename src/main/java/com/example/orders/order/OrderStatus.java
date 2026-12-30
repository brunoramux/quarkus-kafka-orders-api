package com.example.orders.order;

/**
 * Estados do pedido e transições permitidas:
 * <pre>
 * PENDING ──► PAYMENT_PENDING ──► CONFIRMED
 *    │              ├───────────► REJECTED  (pagamento recusado)
 *    │              ├───────────► CANCELLED (cliente/suporte)
 *    │              └───────────► EXPIRED   (prazo de pagamento/reserva)
 *    ├──────────► REJECTED  (estoque insuficiente)
 *    └──────────► CANCELLED (antes da reserva)
 * </pre>
 * CONFIRMED, REJECTED, CANCELLED e EXPIRED são terminais.
 */
public enum OrderStatus {
    PENDING,
    PAYMENT_PENDING,
    CONFIRMED,
    REJECTED,
    CANCELLED,
    EXPIRED
}
