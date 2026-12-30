package com.example.orders.auth;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class AuthSessionRepository implements PanacheRepositoryBase<AuthSession, UUID> {

    public Optional<AuthSession> findByTokenHash(String tokenHash) {
        return find("tokenHash", tokenHash).firstResultOptional();
    }

    public int revokeAllForUser(UUID userId, Instant now) {
        return update("revokedAt = ?1 where user.id = ?2 and revokedAt is null", now, userId);
    }
}
