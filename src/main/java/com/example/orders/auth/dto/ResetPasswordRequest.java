package com.example.orders.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ResetPasswordRequest(
        @NotBlank(message = "token é obrigatório") String token,
        @NotBlank(message = "newPassword é obrigatório")
        @Size(min = 12, max = 128, message = "newPassword deve ter entre 12 e 128 caracteres")
        String newPassword) {
}
