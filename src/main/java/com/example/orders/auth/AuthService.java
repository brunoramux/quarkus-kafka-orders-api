package com.example.orders.auth;

import com.example.orders.audit.AuditService;
import com.example.orders.auth.dto.AuthUserResponse;
import com.example.orders.auth.dto.LoginRequest;
import com.example.orders.auth.dto.LoginResult;
import com.example.orders.auth.dto.RegisterRequest;
import com.example.orders.auth.ratelimit.RateLimiterService;
import com.example.orders.common.error.ApiException;
import com.example.orders.common.error.ConflictException;
import com.example.orders.common.error.InvalidRequestException;
import com.example.orders.common.error.NotFoundException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Casos de uso da autenticação própria (trilha didática).
 *
 * <p>Controles implementados: Argon2id, verificação de e-mail, tokens de uso
 * único armazenados como hash, sessões opacas com hash, bloqueio temporário
 * após falhas, rate limit no Redis, auditoria e mensagens genéricas para não
 * revelar existência de contas.
 */
@ApplicationScoped
public class AuthService {

    private static final Logger LOG = Logger.getLogger(AuthService.class);

    private final AuthUserRepository users;
    private final AuthSessionRepository sessions;
    private final AuthOneTimeTokenRepository tokens;
    private final PasswordHasher passwordHasher;
    private final AuthEmailService emailService;
    private final RateLimiterService rateLimiter;
    private final AuditService audit;
    private final Clock clock;
    private final Duration sessionTtl;
    private final Duration emailVerificationTtl;
    private final Duration passwordResetTtl;
    private final int maxFailedLogins;
    private final Duration lockDuration;
    private final int forgotPerEmail;
    private final int forgotPerIp;
    private final int loginPerIp;
    private final Duration rateLimitWindow;
    private final Counter loginSuccess;
    private final Counter loginFailure;
    private final Counter passwordResets;
    private final String dummyHash;

    @Inject
    public AuthService(AuthUserRepository users,
                       AuthSessionRepository sessions,
                       AuthOneTimeTokenRepository tokens,
                       PasswordHasher passwordHasher,
                       AuthEmailService emailService,
                       RateLimiterService rateLimiter,
                       AuditService audit,
                       Clock clock,
                       MeterRegistry meterRegistry,
                       @ConfigProperty(name = "app.auth.session-ttl") Duration sessionTtl,
                       @ConfigProperty(name = "app.auth.email-verification-ttl") Duration emailVerificationTtl,
                       @ConfigProperty(name = "app.auth.password-reset-ttl") Duration passwordResetTtl,
                       @ConfigProperty(name = "app.auth.max-failed-logins") int maxFailedLogins,
                       @ConfigProperty(name = "app.auth.lock-duration") Duration lockDuration,
                       @ConfigProperty(name = "app.auth.rate-limit.forgot-per-email") int forgotPerEmail,
                       @ConfigProperty(name = "app.auth.rate-limit.forgot-per-ip") int forgotPerIp,
                       @ConfigProperty(name = "app.auth.rate-limit.login-per-ip") int loginPerIp,
                       @ConfigProperty(name = "app.auth.rate-limit.window") Duration rateLimitWindow) {
        this.users = users;
        this.sessions = sessions;
        this.tokens = tokens;
        this.passwordHasher = passwordHasher;
        this.emailService = emailService;
        this.rateLimiter = rateLimiter;
        this.audit = audit;
        this.clock = clock;
        this.sessionTtl = sessionTtl;
        this.emailVerificationTtl = emailVerificationTtl;
        this.passwordResetTtl = passwordResetTtl;
        this.maxFailedLogins = maxFailedLogins;
        this.lockDuration = lockDuration;
        this.forgotPerEmail = forgotPerEmail;
        this.forgotPerIp = forgotPerIp;
        this.loginPerIp = loginPerIp;
        this.rateLimitWindow = rateLimitWindow;
        this.loginSuccess = meterRegistry.counter("auth.login", "result", "success");
        this.loginFailure = meterRegistry.counter("auth.login", "result", "failure");
        this.passwordResets = meterRegistry.counter("auth.password_reset_completed");
        this.dummyHash = passwordHasher.hash("timing-equalization-dummy-password");
    }

    // ------------------------------------------------------------------
    // Cadastro e verificação de e-mail
    // ------------------------------------------------------------------

    @Transactional
    public AuthUserResponse register(RegisterRequest request, String ip) {
        String email = request.email().trim();
        String normalized = normalize(email);
        if (users.findByEmailNormalized(normalized).isPresent()) {
            throw new ConflictException("EMAIL_ALREADY_REGISTERED", "Já existe uma conta com este e-mail.");
        }
        PasswordPolicy.validate(request.password(), email, request.name().trim());

        Instant now = clock.instant();
        AuthUser user = AuthUser.register(UUID.randomUUID(), email, normalized, request.name().trim(),
                passwordHasher.hash(request.password()), "customer", now);
        users.persist(user);
        users.flush();
        issueTokenAndEmail(user, TokenPurpose.EMAIL_VERIFICATION, emailVerificationTtl, now);

        audit.record("user", user.getId().toString(), "USER_REGISTERED", "user", user.getId().toString(), ip, null);
        return toResponse(user);
    }

    @Transactional
    public void verifyEmail(String rawToken, String ip) {
        Instant now = clock.instant();
        AuthOneTimeToken token = requireValidToken(rawToken, TokenPurpose.EMAIL_VERIFICATION, now);
        AuthUser user = token.getUser();
        if (user.getStatus() == AuthUserStatus.PENDING_VERIFICATION) {
            user.verifyEmail(now);
        }
        token.markUsed(now);
        audit.record("user", user.getId().toString(), "EMAIL_VERIFIED", "user", user.getId().toString(), ip, null);
    }

    @Transactional
    public void resendVerification(String email, String ip) {
        Instant now = clock.instant();
        String normalized = normalize(email);
        users.findByEmailNormalized(normalized)
                .filter(user -> user.getStatus() == AuthUserStatus.PENDING_VERIFICATION)
                .ifPresent(user -> {
                    issueTokenAndEmail(user, TokenPurpose.EMAIL_VERIFICATION, emailVerificationTtl, now);
                    audit.record("user", user.getId().toString(), "EMAIL_VERIFICATION_RESENT",
                            "user", user.getId().toString(), ip, null);
                });
        // Resposta é sempre genérica para não revelar se o e-mail existe.
    }

    // ------------------------------------------------------------------
    // Login / logout
    // ------------------------------------------------------------------

    /**
     * dontRollbackOn garante que o contador de tentativas falhas, o bloqueio
     * temporário e a auditoria sejam persistidos mesmo lançando 401/403/423.
     */
    @Transactional(dontRollbackOn = {InvalidCredentialsException.class, AccountLockedException.class,
            EmailNotVerifiedException.class, AccountDisabledException.class})
    public LoginResult login(LoginRequest request, String ip, String userAgent) {
        rateLimiter.check("login-ip", ip, loginPerIp, rateLimitWindow);
        Instant now = clock.instant();
        String normalized = normalize(request.email());
        AuthUser user = users.findByEmailNormalized(normalized).orElse(null);

        if (user == null) {
            // Verificação descartável para equalizar o tempo com o caso de e-mail existente.
            passwordHasher.matches(request.password(), dummyHash);
            loginFailure.increment();
            audit.record("anonymous", "unknown", "LOGIN_FAILED", "user", null, ip, null);
            throw new InvalidCredentialsException();
        }
        if (user.isLocked(now)) {
            loginFailure.increment();
            audit.record("user", user.getId().toString(), "LOGIN_BLOCKED", "user", user.getId().toString(), ip, null);
            throw new AccountLockedException("Conta temporariamente bloqueada após tentativas inválidas.");
        }
        if (!passwordHasher.matches(request.password(), user.getPasswordHash())) {
            user.recordFailedLogin(maxFailedLogins, lockDuration, now);
            loginFailure.increment();
            audit.record("user", user.getId().toString(), "LOGIN_FAILED", "user", user.getId().toString(), ip, null);
            throw new InvalidCredentialsException();
        }
        if (user.getStatus() == AuthUserStatus.PENDING_VERIFICATION) {
            audit.record("user", user.getId().toString(), "LOGIN_BLOCKED_UNVERIFIED", "user", user.getId().toString(), ip, null);
            throw new EmailNotVerifiedException();
        }
        if (user.getStatus() == AuthUserStatus.DISABLED) {
            audit.record("user", user.getId().toString(), "LOGIN_BLOCKED_DISABLED", "user", user.getId().toString(), ip, null);
            throw new AccountDisabledException();
        }

        user.resetLoginFailures(now);
        String rawToken = SecureTokens.generate();
        Instant expiresAt = now.plus(sessionTtl);
        sessions.persist(AuthSession.issue(user, SecureTokens.sha256Hex(rawToken), expiresAt, now,
                truncate(ip, 64), truncate(userAgent, 255)));
        loginSuccess.increment();
        audit.record("user", user.getId().toString(), "LOGIN_SUCCEEDED", "user", user.getId().toString(), ip, null);
        return new LoginResult(toResponse(user), rawToken, expiresAt);
    }

    @Transactional
    public void logout(String rawToken, String ip) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        Instant now = clock.instant();
        sessions.findByTokenHash(SecureTokens.sha256Hex(rawToken)).ifPresent(session -> {
            session.revoke(now);
            audit.record("user", session.getUser().getId().toString(), "LOGOUT",
                    "session", session.getUser().getId().toString(), ip, null);
        });
    }

    @Transactional
    public void logoutAll(UUID userId, String ip) {
        Instant now = clock.instant();
        int revoked = sessions.revokeAllForUser(userId, now);
        audit.record("user", userId.toString(), "LOGOUT_ALL", "user", userId.toString(), ip,
                Map.of("revokedSessions", revoked));
    }

    // ------------------------------------------------------------------
    // Recuperação e troca de senha
    // ------------------------------------------------------------------

    @Transactional
    public void forgotPassword(String email, String rawIp) {
        rateLimiter.check("forgot-ip", rawIp, forgotPerIp, rateLimitWindow);
        String normalized = normalize(email);
        rateLimiter.check("forgot-email", normalized, forgotPerEmail, rateLimitWindow);

        Instant now = clock.instant();
        users.findByEmailNormalized(normalized)
                .filter(user -> user.getStatus() != AuthUserStatus.DISABLED)
                .ifPresent(user -> {
                    issueTokenAndEmail(user, TokenPurpose.PASSWORD_RESET, passwordResetTtl, now);
                    audit.record("user", user.getId().toString(), "PASSWORD_RESET_REQUESTED",
                            "user", user.getId().toString(), rawIp, null);
                });
        // Sempre 202; não revela se o e-mail está cadastrado.
    }

    @Transactional
    public void resetPassword(String rawToken, String newPassword, String ip) {
        Instant now = clock.instant();
        AuthOneTimeToken token = requireValidToken(rawToken, TokenPurpose.PASSWORD_RESET, now);
        AuthUser user = token.getUser();
        if (user.getStatus() == AuthUserStatus.DISABLED) {
            throw new InvalidRequestException("INVALID_OR_EXPIRED_TOKEN", "Token inválido ou expirado.");
        }
        PasswordPolicy.validate(newPassword, user.getEmail(), user.getName());
        if (passwordHasher.matches(newPassword, user.getPasswordHash())) {
            throw new InvalidRequestException("PASSWORD_REUSE", "A nova senha deve ser diferente da senha atual.");
        }

        user.changePassword(passwordHasher.hash(newPassword), now);
        token.markUsed(now);
        tokens.invalidateActive(user.getId(), TokenPurpose.PASSWORD_RESET, now);
        sessions.revokeAllForUser(user.getId(), now);
        emailService.sendPasswordChanged(user.getEmail(), user.getName());
        passwordResets.increment();
        audit.record("user", user.getId().toString(), "PASSWORD_RESET_COMPLETED",
                "user", user.getId().toString(), ip, null);
    }

    @Transactional
    public void changePassword(UUID userId, String currentPassword, String newPassword, String ip) {
        Instant now = clock.instant();
        AuthUser user = users.findById(userId);
        if (user == null) {
            throw new NotFoundException("USER_NOT_FOUND", "Usuário não encontrado.");
        }
        if (!passwordHasher.matches(currentPassword, user.getPasswordHash())) {
            audit.record("user", userId.toString(), "PASSWORD_CHANGE_FAILED", "user", userId.toString(), ip, null);
            throw new InvalidRequestException("INVALID_CURRENT_PASSWORD", "Senha atual incorreta.");
        }
        PasswordPolicy.validate(newPassword, user.getEmail(), user.getName());
        if (passwordHasher.matches(newPassword, user.getPasswordHash())) {
            throw new InvalidRequestException("PASSWORD_REUSE", "A nova senha deve ser diferente da senha atual.");
        }
        user.changePassword(passwordHasher.hash(newPassword), now);
        sessions.revokeAllForUser(userId, now);
        emailService.sendPasswordChanged(user.getEmail(), user.getName());
        audit.record("user", userId.toString(), "PASSWORD_CHANGED", "user", userId.toString(), ip, null);
    }

    public AuthUserResponse me(UUID userId) {
        AuthUser user = users.findById(userId);
        if (user == null) {
            throw new NotFoundException("USER_NOT_FOUND", "Usuário não encontrado.");
        }
        return toResponse(user);
    }

    // ------------------------------------------------------------------
    // Apoio
    // ------------------------------------------------------------------

    private void issueTokenAndEmail(AuthUser user, TokenPurpose purpose, Duration ttl, Instant now) {
        tokens.invalidateActive(user.getId(), purpose, now);
        String rawToken = SecureTokens.generate();
        tokens.persist(AuthOneTimeToken.issue(user, purpose, SecureTokens.sha256Hex(rawToken), now.plus(ttl), now));
        switch (purpose) {
            case EMAIL_VERIFICATION -> emailService.sendVerification(user.getEmail(), user.getName(), rawToken);
            case PASSWORD_RESET -> emailService.sendPasswordReset(user.getEmail(), user.getName(), rawToken);
        }
    }

    private AuthOneTimeToken requireValidToken(String rawToken, TokenPurpose purpose, Instant now) {
        AuthOneTimeToken token = tokens.findByTokenHash(SecureTokens.sha256Hex(rawToken)).orElse(null);
        if (token == null || token.getPurpose() != purpose || !token.isValidAt(now)) {
            throw new InvalidRequestException("INVALID_OR_EXPIRED_TOKEN", "Token inválido ou expirado.");
        }
        return token;
    }

    private static AuthUserResponse toResponse(AuthUser user) {
        return new AuthUserResponse(user.getId(), user.getEmail(), user.getName(), user.getRoles(),
                user.getEmailVerifiedAt() != null, user.getCreatedAt());
    }

    private static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
