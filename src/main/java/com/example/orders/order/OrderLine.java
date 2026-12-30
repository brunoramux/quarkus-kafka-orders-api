package com.example.orders.order;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Linha usada para montar um pedido: produto, preço unitário vigente e quantidade.
 */
public record OrderLine(UUID productId, BigDecimal unitPrice, int quantity) {
}
