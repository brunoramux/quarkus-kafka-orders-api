package com.example.orders.auth.dto;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

public record AuthUserResponse(UUID id, String email, String name, Set<String> roles,
                               boolean emailVerified, Instant createdAt) {
}
