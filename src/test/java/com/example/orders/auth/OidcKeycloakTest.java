package com.example.orders.auth;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integração OIDC real com Keycloak (Dev Services + realm importado de
 * {@code keycloak/realm-orders.json}). Valida Resource Server, audiência,
 * papéis do realm, Client Credentials e controle de acesso por dono do pedido.
 */
@QuarkusTest
@TestProfile(OidcKeycloakTest.KeycloakProfile.class)
class OidcKeycloakTest {

    public static class KeycloakProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "quarkus.oidc.tenant-enabled", "true",
                    "quarkus.oidc.client-id", "orders-api",
                    "quarkus.oidc.token.audience", "orders-api",
                    "quarkus.oidc.roles.role-claim-path", "realm_access/roles",
                    "quarkus.keycloak.devservices.realm-path", "keycloak/realm-orders.json",
                    "quarkus.keycloak.devservices.realm-name", "orders",
                    "quarkus.keycloak.devservices.image-name", "quay.io/keycloak/keycloak:26.8.4",
                    "app.auth.own.enabled", "false");
        }
    }

    @Test
    void semTokenRetorna401EClienteAcessaApenasOsPropriosRecursos() {
        given().when().get("/api/orders").then().statusCode(401);

        String customerToken = token("customer@orders.local", "Customer@123456");
        String adminToken = token("admin@orders.local", "Admin@123456");

        given().header("Authorization", "Bearer " + customerToken)
                .when().get("/api/me")
                .then().statusCode(200)
                .body("email", equalTo("customer@orders.local"));

        // Cliente não pode gerenciar catálogo nem ver relatórios.
        given().header("Authorization", "Bearer " + customerToken)
                .contentType(ContentType.JSON)
                .body("{\"name\":\"X\",\"category\":\"Y\",\"price\":1.00,\"initialStock\":1}")
                .when().post("/api/products")
                .then().statusCode(403).body("code", equalTo("FORBIDDEN"));
        given().header("Authorization", "Bearer " + customerToken)
                .when().get("/api/reports/top-products")
                .then().statusCode(403).body("code", equalTo("FORBIDDEN"));

        // Admin cria o produto.
        String productId = createProduct(adminToken, "10.00", 10);

        // Cliente cria e consulta o próprio pedido.
        String customerOrderId = createOrder(customerToken, productId, 2);
        given().header("Authorization", "Bearer " + customerToken)
                .when().get("/api/orders/{id}", customerOrderId)
                .then().statusCode(200)
                .body("status", equalTo("PENDING"));
        given().header("Authorization", "Bearer " + customerToken)
                .when().get("/api/orders/{id}/history", customerOrderId)
                .then().statusCode(200);

        // Admin cria outro pedido (de outro cliente). O cliente não pode vê-lo (404, sem enumeração).
        String adminOrderId = createOrder(adminToken, productId, 1);
        given().header("Authorization", "Bearer " + customerToken)
                .when().get("/api/orders/{id}", adminOrderId)
                .then().statusCode(404).body("code", equalTo("ORDER_NOT_FOUND"));
        given().header("Authorization", "Bearer " + customerToken)
                .when().get("/api/orders/{id}/payment", adminOrderId)
                .then().statusCode(404).body("code", equalTo("ORDER_NOT_FOUND"));

        // Na listagem, o cliente enxerga somente o próprio pedido.
        List<String> visibleIds = given().header("Authorization", "Bearer " + customerToken)
                .queryParam("size", 100)
                .when().get("/api/orders")
                .then().statusCode(200)
                .extract().path("content.id");
        assertTrue(visibleIds.contains(customerOrderId));
        assertFalse(visibleIds.contains(adminOrderId));

        // Admin enxerga o pedido do cliente.
        given().header("Authorization", "Bearer " + adminToken)
                .when().get("/api/orders/{id}", customerOrderId)
                .then().statusCode(200);
    }

    @Test
    void papeisDoRealmEClientCredentialsSaoAplicados() {
        String adminToken = token("admin@orders.local", "Admin@123456");
        String operatorToken = token("operator@orders.local", "Operator@123456");

        // Operator gerencia catálogo, mas não acessa relatórios.
        createProduct(operatorToken, "5.00", 3);
        given().header("Authorization", "Bearer " + operatorToken)
                .when().get("/api/reports/average-ticket")
                .then().statusCode(403);

        // Admin acessa relatórios e operação administrativa.
        given().header("Authorization", "Bearer " + adminToken)
                .queryParam("from", "2000-01-01T00:00:00Z")
                .queryParam("to", "2100-01-01T00:00:00Z")
                .when().get("/api/reports/average-ticket")
                .then().statusCode(200);
        given().header("Authorization", "Bearer " + adminToken)
                .queryParam("limit", 1)
                .when().post("/api/admin/dlq/replay")
                .then().statusCode(200);

        // Client Credentials (M2M): service account com papel analyst acessa relatórios, mas não catálogo.
        String serviceToken = clientCredentialsToken();
        given().header("Authorization", "Bearer " + serviceToken)
                .queryParam("from", "2000-01-01T00:00:00Z")
                .queryParam("to", "2100-01-01T00:00:00Z")
                .when().get("/api/reports/average-ticket")
                .then().statusCode(200);
        given().header("Authorization", "Bearer " + serviceToken)
                .contentType(ContentType.JSON)
                .body("{\"name\":\"X\",\"category\":\"Y\",\"price\":1.00,\"initialStock\":1}")
                .when().post("/api/products")
                .then().statusCode(403);
    }

    @Test
    void endpointsDeAutenticacaoPropriaFicamDesabilitadosNoModoOidc() {
        given().contentType(ContentType.JSON)
                .body("{\"email\":\"a@b.com\",\"password\":\"whatever\"}")
                .when().post("/api/auth/login")
                .then().statusCode(404)
                .body("code", equalTo("AUTH_MODE_DISABLED"));
    }

    // ------------------------------------------------------------------

    private String authServerUrl() {
        return ConfigProvider.getConfig().getValue("quarkus.oidc.auth-server-url", String.class);
    }

    private String token(String username, String password) {
        Response response = given().contentType(ContentType.URLENC)
                .formParam("grant_type", "password")
                .formParam("client_id", "orders-web")
                .formParam("username", username)
                .formParam("password", password)
                .formParam("scope", "openid profile email")
                .when().post(authServerUrl() + "/protocol/openid-connect/token");
        response.then().statusCode(200).body("access_token", not(containsString(" ")));
        return response.path("access_token");
    }

    private String clientCredentialsToken() {
        Response response = given().contentType(ContentType.URLENC)
                .formParam("grant_type", "client_credentials")
                .formParam("client_id", "orders-service")
                .formParam("client_secret", "orders-service-secret-dev")
                .when().post(authServerUrl() + "/protocol/openid-connect/token");
        response.then().statusCode(200);
        return response.path("access_token");
    }

    private String createProduct(String bearer, String price, int stock) {
        return given().header("Authorization", "Bearer " + bearer)
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"Produto OIDC %s","category":"cat-oidc","price":%s,"initialStock":%d}
                        """.formatted(UUID.randomUUID().toString().substring(0, 8), price, stock))
                .when().post("/api/products")
                .then().statusCode(201)
                .extract().path("id");
    }

    private String createOrder(String bearer, String productId, int quantity) {
        return given().header("Authorization", "Bearer " + bearer)
                .contentType(ContentType.JSON)
                .body("""
                        {"region":"SUL","items":[{"productId":"%s","quantity":%d}]}
                        """.formatted(productId, quantity))
                .when().post("/api/orders")
                .then().statusCode(201)
                .body("items.productId", hasItem(productId))
                .extract().path("id");
    }
}
