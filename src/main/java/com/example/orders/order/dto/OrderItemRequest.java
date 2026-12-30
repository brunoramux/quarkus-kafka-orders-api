package com.example.orders.order.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record OrderItemRequest(
        @NotNull(message = "productId é obrigatório")
        UUID productId,

        @NotNull(message = "quantity é obrigatório")
        @Min(value = 1, message = "quantity deve ser maior ou igual a 1")
        @Max(value = 100_000, message = "quantity deve ser no máximo 100000")
        Integer quantity) {
}
