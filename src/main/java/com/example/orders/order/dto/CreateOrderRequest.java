package com.example.orders.order.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Criação de pedido. Produtos repetidos na mesma lista são rejeitados com 400
 * para que cada produto tenha no máximo um item (garantido também por constraint).
 */
public record CreateOrderRequest(
        @NotBlank(message = "region é obrigatório")
        @Size(max = 60, message = "region deve ter no máximo 60 caracteres")
        String region,

        @NotEmpty(message = "items deve conter pelo menos um item")
        @Size(max = 50, message = "items deve conter no máximo 50 itens")
        List<@Valid OrderItemRequest> items) {
}
