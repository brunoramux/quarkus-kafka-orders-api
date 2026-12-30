package com.example.orders.auth;

import java.util.Set;
import java.util.UUID;

/** Snapshot imutável do usuário autenticado, usado para montar a SecurityIdentity. */
public record AuthIdentity(UUID id, String email, String name, Set<String> roles) {
}
