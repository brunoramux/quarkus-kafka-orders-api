package com.example.orders.auth;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Clock;
import java.util.Optional;

/** Resolve um token de sessão opaco em uma identidade autenticada (com transação própria). */
@ApplicationScoped
public class AuthSessionService {

    private final AuthSessionRepository sessions;
    private final Clock clock;

    @Inject
    public AuthSessionService(AuthSessionRepository sessions, Clock clock) {
        this.sessions = sessions;
        this.clock = clock;
    }

    @Transactional
    public Optional<AuthIdentity> resolve(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        return sessions.findByTokenHash(SecureTokens.sha256Hex(rawToken))
                .filter(session -> session.isValidAt(clock.instant()))
                .map(AuthSession::getUser)
                .map(user -> new AuthIdentity(user.getId(), user.getEmail(), user.getName(), user.getRoles()));
    }
}
