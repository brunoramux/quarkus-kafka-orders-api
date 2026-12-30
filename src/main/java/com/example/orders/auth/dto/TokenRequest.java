package com.example.orders.auth.dto;

import jakarta.validation.constraints.NotBlank;

/** Token opaco recebido por e-mail (verificação de e-mail ou redefinição de senha). */
public record TokenRequest(@NotBlank(message = "token é obrigatório") String token) {
}
