package com.example.orders.product.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

public record CreateProductRequest(
        @NotBlank(message = "name é obrigatório")
        @Size(max = 160, message = "name deve ter no máximo 160 caracteres")
        String name,

        @Size(max = 2000, message = "description deve ter no máximo 2000 caracteres")
        String description,

        @NotBlank(message = "category é obrigatório")
        @Size(max = 80, message = "category deve ter no máximo 80 caracteres")
        String category,

        @NotNull(message = "price é obrigatório")
        @DecimalMin(value = "0.00", message = "price deve ser maior ou igual a 0.00")
        @Digits(integer = 10, fraction = 2, message = "price deve ter até 10 dígitos inteiros e 2 casas decimais")
        BigDecimal price,

        @NotNull(message = "initialStock é obrigatório")
        @Min(value = 0, message = "initialStock deve ser maior ou igual a 0")
        @Max(value = 1_000_000, message = "initialStock deve ser no máximo 1000000")
        Integer initialStock) {
}
