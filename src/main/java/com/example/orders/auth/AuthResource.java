package com.example.orders.auth;

import com.example.orders.auth.dto.AuthUserResponse;
import com.example.orders.auth.dto.ChangePasswordRequest;
import com.example.orders.auth.dto.EmailRequest;
import com.example.orders.auth.dto.LoginRequest;
import com.example.orders.auth.dto.LoginResult;
import com.example.orders.auth.dto.MessageResponse;
import com.example.orders.auth.dto.RegisterRequest;
import com.example.orders.auth.dto.ResetPasswordRequest;
import com.example.orders.auth.dto.TokenRequest;
import com.example.orders.common.error.NotFoundException;
import io.quarkus.security.UnauthorizedException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.validation.Valid;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.time.Duration;
import java.util.UUID;

/**
 * API da autenticação própria (trilha didática). Só existe quando
 * {@code app.auth.own.enabled=true} (perfil {@code own-auth} ou testes);
 * no modo padrão OIDC/Keycloak esses endpoints respondem 404.
 */
@Path("/api/auth")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Autenticação própria", description = "Cadastro, login, recuperação de senha e sessões (trilha didática)")
public class AuthResource {

    private final AuthService authService;
    private final SecurityIdentity identity;
    private final boolean ownEnabled;
    private final String cookieName;
    private final boolean cookieSecure;
    private final Duration sessionTtl;

    @Inject
    public AuthResource(AuthService authService,
                        SecurityIdentity identity,
                        @ConfigProperty(name = "app.auth.own.enabled", defaultValue = "false") boolean ownEnabled,
                        @ConfigProperty(name = "app.auth.cookie-name", defaultValue = "orders_session") String cookieName,
                        @ConfigProperty(name = "app.auth.cookie-secure", defaultValue = "false") boolean cookieSecure,
                        @ConfigProperty(name = "app.auth.session-ttl") Duration sessionTtl) {
        this.authService = authService;
        this.identity = identity;
        this.ownEnabled = ownEnabled;
        this.cookieName = cookieName;
        this.cookieSecure = cookieSecure;
        this.sessionTtl = sessionTtl;
    }

    @POST
    @Path("/register")
    @Operation(summary = "Cadastra um usuário (perfil customer) e envia e-mail de verificação")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response register(@Valid RegisterRequest request, @Context HttpHeaders headers) {
        ensureEnabled();
        AuthUserResponse user = authService.register(request, clientIp(headers));
        return Response.status(Response.Status.CREATED).entity(user).build();
    }

    @POST
    @Path("/verify-email")
    @Operation(summary = "Ativa a conta a partir do token enviado por e-mail")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response verifyEmail(@Valid TokenRequest request, @Context HttpHeaders headers) {
        ensureEnabled();
        authService.verifyEmail(request.token(), clientIp(headers));
        return Response.noContent().build();
    }

    @POST
    @Path("/resend-verification")
    @Operation(summary = "Reenvia o e-mail de verificação (resposta sempre genérica)")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response resendVerification(@Valid EmailRequest request, @Context HttpHeaders headers) {
        ensureEnabled();
        authService.resendVerification(request.email(), clientIp(headers));
        return Response.accepted(new MessageResponse(
                "Se o e-mail estiver pendente de verificação, enviaremos um novo link.")).build();
    }

    @POST
    @Path("/login")
    @Operation(summary = "Autentica com e-mail e senha; define o cookie de sessão HttpOnly")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response login(@Valid LoginRequest request, @Context HttpHeaders headers) {
        ensureEnabled();
        LoginResult result = authService.login(request, clientIp(headers), headers.getHeaderString("User-Agent"));
        return Response.ok(result.user())
                .header(HttpHeaders.SET_COOKIE, sessionCookie(result.sessionToken(), sessionTtl))
                .build();
    }

    @POST
    @Path("/logout")
    @Operation(summary = "Encerra a sessão atual e expira o cookie")
    public Response logout(@Context HttpHeaders headers) {
        ensureEnabled();
        authService.logout(sessionToken(headers), clientIp(headers));
        return Response.noContent()
                .header(HttpHeaders.SET_COOKIE, sessionCookie("", Duration.ZERO))
                .build();
    }

    @POST
    @Path("/logout-all")
    @Operation(summary = "Encerra todas as sessões do usuário autenticado")
    public Response logoutAll(@Context HttpHeaders headers) {
        ensureEnabled();
        authService.logoutAll(requireUserId(), clientIp(headers));
        return Response.noContent()
                .header(HttpHeaders.SET_COOKIE, sessionCookie("", Duration.ZERO))
                .build();
    }

    @GET
    @Path("/me")
    @Operation(summary = "Dados do usuário autenticado no módulo próprio")
    public AuthUserResponse me() {
        ensureEnabled();
        return authService.me(requireUserId());
    }

    @POST
    @Path("/password/forgot")
    @Operation(summary = "Solicita recuperação de senha (resposta sempre 202 para evitar enumeração)")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response forgotPassword(@Valid EmailRequest request, @Context HttpHeaders headers) {
        ensureEnabled();
        authService.forgotPassword(request.email(), clientIp(headers));
        return Response.accepted(new MessageResponse(
                "Se o e-mail estiver cadastrado, enviaremos instruções para redefinir a senha.")).build();
    }

    @POST
    @Path("/password/reset")
    @Operation(summary = "Redefine a senha com o token de uso único e revoga todas as sessões")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response resetPassword(@Valid ResetPasswordRequest request, @Context HttpHeaders headers) {
        ensureEnabled();
        authService.resetPassword(request.token(), request.newPassword(), clientIp(headers));
        return Response.noContent().build();
    }

    @POST
    @Path("/password/change")
    @Operation(summary = "Troca a senha do usuário autenticado (revoga todas as sessões)")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response changePassword(@Valid ChangePasswordRequest request, @Context HttpHeaders headers) {
        ensureEnabled();
        authService.changePassword(requireUserId(), request.currentPassword(), request.newPassword(),
                clientIp(headers));
        return Response.noContent()
                .header(HttpHeaders.SET_COOKIE, sessionCookie("", Duration.ZERO))
                .build();
    }

    // ------------------------------------------------------------------

    private void ensureEnabled() {
        if (!ownEnabled) {
            throw new NotFoundException("AUTH_MODE_DISABLED",
                    "A autenticação própria está desabilitada. Use o OIDC/Keycloak (perfil padrão).");
        }
    }

    private UUID requireUserId() {
        if (identity.isAnonymous()) {
            throw new UnauthorizedException("Autenticação necessária.");
        }
        Object sub = identity.getAttribute("sub");
        if (sub == null) {
            throw new UnauthorizedException("Sessão inválida.");
        }
        return UUID.fromString(sub.toString());
    }

    private String sessionToken(HttpHeaders headers) {
        var cookie = headers.getCookies().get(cookieName);
        return cookie == null ? null : cookie.getValue();
    }

    private String sessionCookie(String value, Duration maxAge) {
        StringBuilder builder = new StringBuilder(cookieName).append('=').append(value)
                .append("; Path=/; HttpOnly; SameSite=Lax; Max-Age=").append(maxAge.toSeconds());
        if (cookieSecure) {
            builder.append("; Secure");
        }
        return builder.toString();
    }

    private static String clientIp(HttpHeaders headers) {
        String forwarded = headers.getHeaderString("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String realIp = headers.getHeaderString("X-Real-IP");
        return realIp == null || realIp.isBlank() ? "unknown" : realIp.trim();
    }
}
