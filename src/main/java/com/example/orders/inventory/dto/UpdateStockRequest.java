package com.example.orders.inventory.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Define o saldo absoluto de estoque do produto (não é um ajuste relativo).
 */
public record UpdateStockRequest(
        @NotNull(message = "quantity é obrigatório")
        @Min(value = 0, message = "quantity deve ser maior ou igual a 0")
        @Max(value = 1_000_000, message = "quantity deve ser no máximo 1000000")
        Integer quantity) {
}
