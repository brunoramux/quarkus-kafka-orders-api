package com.example.orders.auth;

import com.example.orders.support.TestDataFixture;
import io.quarkus.mailer.Mail;
import io.quarkus.mailer.MockMailbox;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testa o módulo de autenticação própria de ponta a ponta (sem @TestSecurity):
 * cadastro, verificação de e-mail via MockMailbox, login com cookie HttpOnly,
 * sessão, recuperação de senha, troca de senha, rate limit e bloqueio.
 */
@QuarkusTest
class AuthApiTest {

    private static final String PASSWORD = "StrongPass123!";
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[?&]token=([A-Za-z0-9_-]+)");

    @Inject
    MockMailbox mailbox;

    @Inject
    TestDataFixture fixture;

    @Test
    void cadastroVerificacaoLoginSessaoMeELogout() {
        String email = uniqueEmail();
        String name = "Maria Silva";

        given().contentType(ContentType.JSON)
                .body("""
                        {"email":"%s","name":"%s","password":"%s"}
                        """.formatted(email, name, PASSWORD))
                .when().post("/api/auth/register")
                .then().statusCode(201)
                .body("email", equalTo(email))
                .body("emailVerified", equalTo(false))
                .body("roles", hasItem("customer"));

        // Antes de verificar o e-mail, o login é bloqueado.
        given().contentType(ContentType.JSON)
                .body(loginBody(email, PASSWORD))
                .when().post("/api/auth/login")
                .then().statusCode(403).body("code", equalTo("EMAIL_NOT_VERIFIED"));

        String verificationToken = lastTokenFromEmail(email, "Confirme seu e-mail");
        assertNotNull(verificationToken);

        given().contentType(ContentType.JSON).body("{\"token\":\"" + verificationToken + "\"}")
                .when().post("/api/auth/verify-email")
                .then().statusCode(204);

        // Token de verificação é de uso único.
        given().contentType(ContentType.JSON).body("{\"token\":\"" + verificationToken + "\"}")
                .when().post("/api/auth/verify-email")
                .then().statusCode(400).body("code", equalTo("INVALID_OR_EXPIRED_TOKEN"));

        Response login = given().contentType(ContentType.JSON)
                .header("User-Agent", "AuthApiTest/1.0")
                .body(loginBody(email, PASSWORD))
                .when().post("/api/auth/login");
        login.then().statusCode(200)
                .body("email", equalTo(email))
                .body("emailVerified", equalTo(true));
        String setCookie = login.getHeader("Set-Cookie");
        assertNotNull(setCookie);
        assertTrue(setCookie.startsWith("orders_session="), setCookie);
        assertTrue(setCookie.contains("HttpOnly"), setCookie);
        assertTrue(setCookie.contains("SameSite=Lax"), setCookie);
        String session = cookieValue(login);
        assertFalse(session.isBlank());

        // Sessão válida acessa o módulo próprio, o perfil de cliente e os pedidos do próprio cliente.
        given().cookie("orders_session", session)
                .when().get("/api/auth/me")
                .then().statusCode(200).body("email", equalTo(email));
        given().cookie("orders_session", session)
                .when().get("/api/me")
                .then().statusCode(200).body("email", equalTo(email)).body("id", notNullValue());
        given().cookie("orders_session", session)
                .when().get("/api/orders")
                .then().statusCode(200).body("totalElements", equalTo(0));

        // Sem cookie, endpoints protegidos retornam 401.
        given().when().get("/api/auth/me").then().statusCode(401);
        given().when().get("/api/orders").then().statusCode(401);

        // Logout revoga a sessão e expira o cookie.
        Response logout = given().cookie("orders_session", session)
                .when().post("/api/auth/logout");
        logout.then().statusCode(204).header("Set-Cookie", containsString("Max-Age=0"));
        given().cookie("orders_session", session)
                .when().get("/api/auth/me")
                .then().statusCode(401);

        // Novo login funciona após o logout.
        login(email, PASSWORD).then().statusCode(200);
    }

    @Test
    void recuperacaoDeSenhaRevogaSessoesEInvalidaToken() {
        String email = uniqueEmail();
        registerAndVerify(email, "João Souza");
        String oldSession1 = cookieValue(login(email, PASSWORD).then().statusCode(200).extract().response());
        String oldSession2 = cookieValue(login(email, PASSWORD).then().statusCode(200).extract().response());

        // E-mail inexistente e existente recebem a mesma resposta 202 (sem enumeração).
        String unknown = uniqueEmail();
        String bodyKnown = given().contentType(ContentType.JSON).body("{\"email\":\"" + email + "\"}")
                .when().post("/api/auth/password/forgot")
                .then().statusCode(202).extract().asString();
        String bodyUnknown = given().contentType(ContentType.JSON).body("{\"email\":\"" + unknown + "\"}")
                .when().post("/api/auth/password/forgot")
                .then().statusCode(202).extract().asString();
        assertEquals(bodyKnown, bodyUnknown);

        String resetToken = lastTokenFromEmail(email, "Redefinição de senha");
        assertNotNull(resetToken);

        // Política de senha: sem número é rejeitada.
        given().contentType(ContentType.JSON)
                .body("{\"token\":\"" + resetToken + "\",\"newPassword\":\"abcdefghijkl\"}")
                .when().post("/api/auth/password/reset")
                .then().statusCode(400).body("code", equalTo("WEAK_PASSWORD"));

        // Senha igual à atual é rejeitada.
        given().contentType(ContentType.JSON)
                .body("{\"token\":\"" + resetToken + "\",\"newPassword\":\"" + PASSWORD + "\"}")
                .when().post("/api/auth/password/reset")
                .then().statusCode(400).body("code", equalTo("PASSWORD_REUSE"));

        String newPassword = "NewStrongPass456!";
        given().contentType(ContentType.JSON)
                .body("{\"token\":\"" + resetToken + "\",\"newPassword\":\"" + newPassword + "\"}")
                .when().post("/api/auth/password/reset")
                .then().statusCode(204);

        // Token é de uso único.
        given().contentType(ContentType.JSON)
                .body("{\"token\":\"" + resetToken + "\",\"newPassword\":\"AnotherStrong789!\"}")
                .when().post("/api/auth/password/reset")
                .then().statusCode(400).body("code", equalTo("INVALID_OR_EXPIRED_TOKEN"));

        // Todas as sessões antigas foram revogadas.
        given().cookie("orders_session", oldSession1).when().get("/api/auth/me").then().statusCode(401);
        given().cookie("orders_session", oldSession2).when().get("/api/auth/me").then().statusCode(401);

        // Senha antiga não funciona; a nova sim.
        login(email, PASSWORD).then().statusCode(401).body("code", equalTo("INVALID_CREDENTIALS"));
        login(email, newPassword).then().statusCode(200);

        // E-mail de confirmação de alteração enviado.
        assertTrue(mailbox.getMessagesSentTo(email).stream()
                .anyMatch(mail -> "Sua senha foi alterada".equals(mail.getSubject())));
        assertTrue(fixture.auditCount("PASSWORD_RESET_COMPLETED", null) >= 1);
    }

    @Test
    void trocaDeSenhaExigeSenhaAtualERevogaSessoes() {
        String email = uniqueEmail();
        registerAndVerify(email, "Ana Costa");
        String session = cookieValue(login(email, PASSWORD).then().statusCode(200).extract().response());

        given().cookie("orders_session", session).contentType(ContentType.JSON)
                .body("{\"currentPassword\":\"WrongPass123!\",\"newPassword\":\"ChangedPass789!\"}")
                .when().post("/api/auth/password/change")
                .then().statusCode(400).body("code", equalTo("INVALID_CURRENT_PASSWORD"));

        given().cookie("orders_session", session).contentType(ContentType.JSON)
                .body("{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"ChangedPass789!\"}")
                .when().post("/api/auth/password/change")
                .then().statusCode(204);

        given().cookie("orders_session", session).when().get("/api/auth/me").then().statusCode(401);
        login(email, PASSWORD).then().statusCode(401);
        login(email, "ChangedPass789!").then().statusCode(200);
    }

    @Test
    void bloqueiaContaAposTentativasInvalidas() {
        String email = uniqueEmail();
        registerAndVerify(email, "Pedro Lima");

        for (int attempt = 1; attempt <= 5; attempt++) {
            login(email, "WrongPass123!").then().statusCode(401).body("code", equalTo("INVALID_CREDENTIALS"));
        }
        // Sexta tentativa, agora com a senha correta, encontra a conta bloqueada.
        login(email, PASSWORD).then().statusCode(423).body("code", equalTo("ACCOUNT_LOCKED"));
        assertTrue(fixture.auditCount("LOGIN_FAILED", null) >= 5);
        assertTrue(fixture.auditCount("LOGIN_BLOCKED", null) >= 1);
    }

    @Test
    void rateLimitNaRecuperacaoDeSenhaPorEmail() {
        String email = uniqueEmail();
        String body = "{\"email\":\"" + email + "\"}";
        given().contentType(ContentType.JSON).body(body).when().post("/api/auth/password/forgot").then().statusCode(202);
        given().contentType(ContentType.JSON).body(body).when().post("/api/auth/password/forgot").then().statusCode(202);
        given().contentType(ContentType.JSON).body(body).when().post("/api/auth/password/forgot")
                .then().statusCode(429).body("code", equalTo("RATE_LIMIT_EXCEEDED"));
    }

    @Test
    void validacoesDeEntradaEErros() {
        given().contentType(ContentType.JSON)
                .body("{\"email\":\"invalido\",\"name\":\"\",\"password\":\"curta\"}")
                .when().post("/api/auth/register")
                .then().statusCode(400).body("code", equalTo("VALIDATION_ERROR"));

        String email = uniqueEmail();
        registerAndVerify(email, "Carla Mendes");
        given().contentType(ContentType.JSON)
                .body("""
                        {"email":"%s","name":"Outra","password":"%s"}
                        """.formatted(email, PASSWORD))
                .when().post("/api/auth/register")
                .then().statusCode(409).body("code", equalTo("EMAIL_ALREADY_REGISTERED"));

        // Senha contendo o e-mail é rejeitada pela política.
        String another = uniqueEmail("joana");
        String localPart = another.substring(0, another.indexOf('@'));
        given().contentType(ContentType.JSON)
                .body("""
                        {"email":"%s","name":"Joana","password":"x1%s!"}
                        """.formatted(another, localPart))
                .when().post("/api/auth/register")
                .then().statusCode(400).body("code", equalTo("WEAK_PASSWORD"));
    }

    // ------------------------------------------------------------------

    private String uniqueEmail() {
        return "user-" + UUID.randomUUID() + "@example.com";
    }

    private String uniqueEmail(String prefix) {
        return prefix + "." + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
    }

    private static String loginBody(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }

    private void registerAndVerify(String email, String name) {
        given().contentType(ContentType.JSON)
                .body("""
                        {"email":"%s","name":"%s","password":"%s"}
                        """.formatted(email, name, PASSWORD))
                .when().post("/api/auth/register")
                .then().statusCode(201);
        String token = lastTokenFromEmail(email, "Confirme seu e-mail");
        assertNotNull(token, "Token de verificação deveria ter sido enviado");
        given().contentType(ContentType.JSON).body("{\"token\":\"" + token + "\"}")
                .when().post("/api/auth/verify-email")
                .then().statusCode(204);
    }

    private Response login(String email, String password) {
        return given().contentType(ContentType.JSON).body(loginBody(email, password))
                .when().post("/api/auth/login");
    }

    private String lastTokenFromEmail(String email, String subject) {
        List<Mail> messages = mailbox.getMessagesSentTo(email);
        for (int i = messages.size() - 1; i >= 0; i--) {
            Mail mail = messages.get(i);
            if (subject.equals(mail.getSubject()) && mail.getText() != null) {
                Matcher matcher = TOKEN_PATTERN.matcher(mail.getText());
                if (matcher.find()) {
                    return matcher.group(1);
                }
            }
        }
        return null;
    }

    private static String cookieValue(Response response) {
        String header = response.getHeader("Set-Cookie");
        assertNotNull(header);
        String pair = header.split(";", 2)[0];
        return pair.substring(pair.indexOf('=') + 1);
    }
}
