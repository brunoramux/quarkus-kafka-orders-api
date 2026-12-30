package com.example.orders.order.dto;

/** Resultado interno da criação de pedido; {@code replayed} indica Idempotency-Key reutilizada. */
public record OrderCreationResult(OrderResponse order, boolean replayed) {
}
