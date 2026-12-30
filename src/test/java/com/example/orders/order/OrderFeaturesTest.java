package com.example.orders.order;

import com.example.orders.support.TestDataFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Idempotência na criação, paginação por cursor, cancelamento antes da reserva
 * e ledger de estoque.
 */
@QuarkusTest
@TestSecurity(user = "test-admin", roles = {"admin"})
class OrderFeaturesTest {

    @Inject
    TestDataFixture fixture;

    @Test
    void idempotencyKeyReplayEConflitoDeCorpo() {
        UUID productId = createProduct("5.00", 20);
        String product = productId.toString();
        String body1 = orderBody(product, 1);
        String body2 = orderBody(product, 2);

        String key = "idem-" + UUID.randomUUID();
        Response first = given().header("Idempotency-Key", key).contentType(ContentType.JSON).body(body1)
                .when().post("/api/orders");
        first.then().statusCode(201);
        org.junit.jupiter.api.Assertions.assertNull(first.getHeader("Idempotent-Replayed"));
        String orderId = first.path("id");

        // Mesmo corpo + mesma chave: devolve o mesmo pedido, sinalizando replay.
        Response second = given().header("Idempotency-Key", key).contentType(ContentType.JSON).body(body1)
                .when().post("/api/orders");
        second.then().statusCode(201)
                .header("Idempotent-Replayed", equalTo("true"))
                .body("id", equalTo(orderId));

        // Mesma chave com corpo diferente: 409.
        given().header("Idempotency-Key", key).contentType(ContentType.JSON).body(body2)
                .when().post("/api/orders")
                .then().statusCode(409).body("code", equalTo("IDEMPOTENCY_KEY_REUSED"));

        // Outra chave cria outro pedido.
        Response other = given().header("Idempotency-Key", key + "-2").contentType(ContentType.JSON).body(body2)
                .when().post("/api/orders");
        other.then().statusCode(201);
        String otherOrderId = other.path("id");
        assertNotEquals(orderId, otherOrderId);

        // Chave longa demais: 400.
        given().header("Idempotency-Key", "x".repeat(101)).contentType(ContentType.JSON).body(body1)
                .when().post("/api/orders")
                .then().statusCode(400).body("code", equalTo("INVALID_IDEMPOTENCY_KEY"));

        // O replay não pode ter criado um segundo order.created para o mesmo pedido.
        Awaitility.await("pedido idempotente confirmado")
                .atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(250))
                .until(() -> "CONFIRMED".equals(fixture.orderStatus(UUID.fromString(orderId))));
        long createdEvents = fixture.outboxRowsForAggregate(orderId).stream()
                .filter(row -> row.eventType().equals("order.created")).count();
        assertEquals(1, createdEvents);

        Awaitility.await("segundo pedido confirmado")
                .atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(250))
                .until(() -> "CONFIRMED".equals(fixture.orderStatus(UUID.fromString(otherOrderId))));
    }

    @Test
    void feedPorCursorPercorrePedidosSemSobreposicao() {
        String id1 = fixture.seedNonConfirmedOrder(OrderStatus.PENDING, "SUL", new BigDecimal("10.00"),
                Instant.parse("2100-01-01T00:00:01Z")).toString();
        String id2 = fixture.seedNonConfirmedOrder(OrderStatus.PENDING, "SUL", new BigDecimal("20.00"),
                Instant.parse("2100-01-01T00:00:02Z")).toString();
        String id3 = fixture.seedNonConfirmedOrder(OrderStatus.PENDING, "NORTE", new BigDecimal("30.00"),
                Instant.parse("2100-01-01T00:00:03Z")).toString();

        Response page1 = given().queryParam("limit", 2).queryParam("status", "PENDING")
                .when().get("/api/orders/feed");
        page1.then().statusCode(200)
                .body("content", hasSize(2))
                .body("content.id", contains(id3, id2))
                .body("hasNext", equalTo(true))
                .body("nextCursor", notNullValue());
        String cursor = page1.path("nextCursor");

        Response page2 = given().queryParam("limit", 2).queryParam("status", "PENDING").queryParam("cursor", cursor)
                .when().get("/api/orders/feed");
        page2.then().statusCode(200)
                .body("content[0].id", equalTo(id1))
                .body("content.id", not(org.hamcrest.Matchers.hasItem(id3)))
                .body("content.id", not(org.hamcrest.Matchers.hasItem(id2)));

        // Parâmetros inválidos.
        given().queryParam("cursor", "nao-e-cursor").when().get("/api/orders/feed")
                .then().statusCode(400).body("code", equalTo("INVALID_CURSOR"));
        given().queryParam("limit", 0).when().get("/api/orders/feed")
                .then().statusCode(400).body("code", equalTo("INVALID_LIMIT"));
        given().queryParam("limit", 101).when().get("/api/orders/feed")
                .then().statusCode(400).body("code", equalTo("INVALID_LIMIT"));
    }

    @Test
    void cancelaPedidoPendingAntesDaReserva() {
        UUID productId = createProduct("4.00", 5);
        UUID orderId = fixture.seedPendingOrder(productId, new BigDecimal("4.00"), 2, "SUL");

        given().queryParam("reason", "Cliente desistiu")
                .when().post("/api/orders/{id}/cancel", orderId)
                .then().statusCode(200)
                .body("status", equalTo("CANCELLED"));

        given().when().get("/api/orders/{id}/history", orderId)
                .then().statusCode(200)
                .body("toStatus", contains("PENDING", "CANCELLED"))
                .body("reason", contains((String) null, "Cliente desistiu"));

        // Nenhuma reserva foi criada e o saldo está intacto.
        given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200)
                .body("quantity", equalTo(5))
                .body("reservedQuantity", equalTo(0));

        // Segundo cancelamento é conflito de estado.
        given().when().post("/api/orders/{id}/cancel", orderId)
                .then().statusCode(409).body("code", equalTo("ORDER_NOT_CANCELLABLE"));
        given().when().post("/api/orders/{id}/cancel", UUID.randomUUID())
                .then().statusCode(404).body("code", equalTo("ORDER_NOT_FOUND"));
    }

    @Test
    void ledgerRegistraEntradasAjustesReservaEConsumo() {
        UUID productId = createProduct("5.00", 10);

        given().contentType(ContentType.JSON).body("{\"quantity\":15}")
                .when().put("/api/products/{id}/stock", productId)
                .then().statusCode(200).body("quantity", equalTo(15)).body("reservedQuantity", equalTo(0));
        given().contentType(ContentType.JSON).body("{\"quantity\":12}")
                .when().put("/api/products/{id}/stock", productId)
                .then().statusCode(200).body("quantity", equalTo(12)).body("availableQuantity", equalTo(12));

        String orderId = given().contentType(ContentType.JSON).body(orderBody(productId.toString(), 2))
                .when().post("/api/orders")
                .then().statusCode(201).extract().path("id");
        Awaitility.await("pedido confirmado")
                .atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(250))
                .until(() -> "CONFIRMED".equals(fixture.orderStatus(UUID.fromString(orderId))));

        given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200)
                .body("quantity", equalTo(10))
                .body("reservedQuantity", equalTo(0))
                .body("availableQuantity", equalTo(10));

        given().when().get("/api/products/{id}/stock/movements", productId)
                .then().statusCode(200)
                .body("movementType", contains("RESTOCK", "RESTOCK", "ADJUST", "RESERVE", "CONSUME"))
                .body("quantity", contains(10, 5, 3, 2, 2));
        assertTrue(fixture.auditCount("ORDER_CONFIRMED", orderId) >= 1);
    }

    // ------------------------------------------------------------------

    private static String orderBody(String productId, int quantity) {
        return """
                {"region":"SUL","items":[{"productId":"%s","quantity":%d}]}
                """.formatted(productId, quantity);
    }

    private UUID createProduct(String price, int stock) {
        String body = """
                {"name":"Produto %s","category":"cat-features","price":%s,"initialStock":%d}
                """.formatted(UUID.randomUUID().toString().substring(0, 8), price, stock);
        String id = given().contentType(ContentType.JSON).body(body)
                .when().post("/api/products")
                .then().statusCode(201).extract().path("id");
        return UUID.fromString(id);
    }
}
