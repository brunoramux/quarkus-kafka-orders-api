package com.example.orders.auth;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/** Sessão opaca; o banco guarda apenas SHA-256 do token entregue no cookie. */
@Entity
@Table(name = "auth_sessions")
public class AuthSession extends PanacheEntityBase {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private AuthUser user;

    @Column(name = "token_hash", nullable = false, length = 64, updatable = false)
    private String tokenHash;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "last_used_at")
    private Instant lastUsedAt;

    @Column(name = "ip_address", length = 64)
    private String ipAddress;

    @Column(name = "user_agent", length = 255)
    private String userAgent;

    protected AuthSession() {
    }

    public static AuthSession issue(AuthUser user, String tokenHash, Instant expiresAt, Instant now,
                                    String ipAddress, String userAgent) {
        AuthSession session = new AuthSession();
        session.id = UUID.randomUUID();
        session.user = user;
        session.tokenHash = tokenHash;
        session.expiresAt = expiresAt;
        session.createdAt = now;
        session.lastUsedAt = now;
        session.ipAddress = ipAddress;
        session.userAgent = userAgent;
        return session;
    }

    public void revoke(Instant now) {
        if (this.revokedAt == null) {
            this.revokedAt = now;
        }
    }

    public boolean isValidAt(Instant now) {
        return revokedAt == null && expiresAt.isAfter(now) && user.getStatus() == AuthUserStatus.ACTIVE;
    }

    public AuthUser getUser() {
        return user;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }
}
