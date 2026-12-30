package com.example.orders.auth;

import io.quarkus.security.identity.IdentityProviderManager;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.quarkus.vertx.http.runtime.security.ChallengeData;
import io.quarkus.vertx.http.runtime.security.HttpAuthenticationMechanism;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import io.vertx.core.http.Cookie;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Mecanismo HTTP da autenticação própria: lê o cookie de sessão, resolve o
 * token opaco no banco (em worker thread, pois é bloqueante) e monta a
 * {@link SecurityIdentity} com papéis/atributos usados por {@code @RolesAllowed}
 * e pelo provisionamento de cliente. Fica inerte quando {@code app.auth.own.enabled=false}
 * (modo OIDC).
 */
@ApplicationScoped
public class OwnSessionAuthenticationMechanism implements HttpAuthenticationMechanism {

    private final boolean enabled;
    private final String cookieName;
    private final AuthSessionService sessionService;

    @Inject
    public OwnSessionAuthenticationMechanism(
            @ConfigProperty(name = "app.auth.own.enabled", defaultValue = "false") boolean enabled,
            @ConfigProperty(name = "app.auth.cookie-name", defaultValue = "orders_session") String cookieName,
            AuthSessionService sessionService) {
        this.enabled = enabled;
        this.cookieName = cookieName;
        this.sessionService = sessionService;
    }

    @Override
    public Uni<SecurityIdentity> authenticate(RoutingContext context, IdentityProviderManager identityProviderManager) {
        if (!enabled) {
            return Uni.createFrom().nullItem();
        }
        Cookie cookie = context.request().getCookie(cookieName);
        if (cookie == null || cookie.getValue() == null || cookie.getValue().isBlank()) {
            return Uni.createFrom().nullItem();
        }
        String rawToken = cookie.getValue();
        return Uni.createFrom().deferred(() -> sessionService.resolve(rawToken)
                        .map(OwnSessionAuthenticationMechanism::toIdentity)
                        .map(Uni.createFrom()::item)
                        .orElseGet(Uni.createFrom()::nullItem))
                .runSubscriptionOn(Infrastructure.getDefaultWorkerPool());
    }

    @Override
    public Uni<ChallengeData> getChallenge(RoutingContext context) {
        return Uni.createFrom().item(new ChallengeData(401, "WWW-Authenticate", "Session realm=\"orders\""));
    }

    private static SecurityIdentity toIdentity(AuthIdentity user) {
        return QuarkusSecurityIdentity.builder()
                .setPrincipal((java.security.Principal) () -> user.email())
                .addRoles(user.roles())
                .addAttribute("auth_provider", "own")
                .addAttribute("sub", user.id().toString())
                .addAttribute("email", user.email())
                .addAttribute("name", user.name())
                .build();
    }
}
