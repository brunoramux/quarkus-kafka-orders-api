package com.example.orders.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RegisterRequest(
        @NotBlank(message = "email é obrigatório")
        @Email(message = "email inválido")
        @Size(max = 320, message = "email deve ter no máximo 320 caracteres")
        String email,

        @NotBlank(message = "name é obrigatório")
        @Size(max = 160, message = "name deve ter no máximo 160 caracteres")
        String name,

        @NotBlank(message = "password é obrigatório")
        @Size(min = 12, max = 128, message = "password deve ter entre 12 e 128 caracteres")
        String password) {
}
