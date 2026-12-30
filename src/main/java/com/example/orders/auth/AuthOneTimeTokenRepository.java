package com.example.orders.auth;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class AuthOneTimeTokenRepository implements PanacheRepositoryBase<AuthOneTimeToken, UUID> {

    public Optional<AuthOneTimeToken> findByTokenHash(String tokenHash) {
        return find("tokenHash", tokenHash).firstResultOptional();
    }

    /** Invalida tokens ativos do mesmo propósito antes de emitir um novo. */
    public int invalidateActive(UUID userId, TokenPurpose purpose, Instant now) {
        return update("usedAt = ?1 where user.id = ?2 and purpose = ?3 and usedAt is null", now, userId, purpose);
    }
}
