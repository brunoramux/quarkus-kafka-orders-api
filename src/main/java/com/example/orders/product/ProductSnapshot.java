package com.example.orders.product;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Visão imutável do produto usada por outros módulos (ex.: pedidos), evitando
 * vazar a entidade JPA para fora do módulo {@code product}.
 */
public record ProductSnapshot(UUID id, String name, BigDecimal price, boolean active) {
}
