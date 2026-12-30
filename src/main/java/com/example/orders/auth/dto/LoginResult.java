package com.example.orders.auth.dto;

import java.time.Instant;

/** Resultado interno do login: resposta pública + token opaco que vai no cookie. */
public record LoginResult(AuthUserResponse user, String sessionToken, Instant expiresAt) {
}
