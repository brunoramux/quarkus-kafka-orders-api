package com.example.orders.order;

import com.example.orders.support.TestDataFixture;
import io.quarkus.mailer.Mail;
import io.quarkus.mailer.MockMailbox;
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
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestSecurity(user = "test-admin", roles = {"admin"})
class OrderFlowTest {

    @Inject
    TestDataFixture fixture;

    @Inject
    MockMailbox mailbox;

    @Test
    void criaPedidoGravaOutboxEPublicaAteConfirmarComBaixaDeEstoque() {
        String customerEmail = "test-admin@unknown.local";
        long confirmedEmailsBefore = fixture.emailCountToWithSubject(customerEmail, "Pagamento aprovado — pedido confirmado");
        String productA = createProduct("Teclado Mecânico", "10.00", 5);
        String productB = createProduct("Mouse Sem Fio", "2.50", 4);

        String requestBody = """
                {"region":"SUDESTE","items":[
                  {"productId":"%s","quantity":2},
                  {"productId":"%s","quantity":4}
                ]}
                """.formatted(productA, productB);

        Response created = given().contentType(ContentType.JSON).body(requestBody)
                .when().post("/api/orders")
                .then()
                .statusCode(201)
                .body("status", equalTo("PENDING"))
                .body("region", equalTo("SUDESTE"))
                .body("totalAmount", equalTo(30.00f)) // 2*10.00 + 4*2.50
                .body("confirmedAt", nullValue())
                .body("rejectionReason", nullValue())
                .body("items", hasSize(2))
                .body("items.productId", containsInAnyOrder(productA, productB))
                .body("items.unitPrice", containsInAnyOrder(10.00f, 2.50f))
                .body("items.lineTotal", containsInAnyOrder(20.00f, 10.00f))
                .extract().response();

        String orderId = created.path("id");
        assertNotNull(orderId);
        assertTrue(created.getHeader("Location").endsWith("/api/orders/" + orderId));

        // O pedido percorre: order.created -> reserva (PAYMENT_PENDING) -> payment.requested ->
        // gateway simulado aprova -> payment.approved -> consome reserva e confirma (CONFIRMED).
        Awaitility.await("pedido confirmado após passar pelo Outbox, Kafka e pagamento simulado")
                .atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(250))
                .until(() -> orderStatus(orderId).equals("CONFIRMED"));

        given().when().get("/api/orders/{id}", orderId)
                .then().statusCode(200)
                .body("status", equalTo("CONFIRMED"))
                .body("confirmedAt", notNullValue())
                .body("rejectionReason", nullValue())
                .body("customerId", notNullValue())
                .body("items", hasSize(2));

        // Histórico de transições registrado.
        given().when().get("/api/orders/{id}/history", orderId)
                .then().statusCode(200)
                .body("toStatus", contains("PENDING", "PAYMENT_PENDING", "CONFIRMED"))
                .body("changedBy", contains("customer:" + created.path("customerId"), "system:settlement", "system:payment"));

        // Estoque físico baixado exatamente uma vez; nenhuma reserva pendente.
        given().when().get("/api/products/{id}/stock", productA)
                .then().statusCode(200)
                .body("quantity", equalTo(3))
                .body("reservedQuantity", equalTo(0))
                .body("availableQuantity", equalTo(3));
        given().when().get("/api/products/{id}/stock", productB)
                .then().statusCode(200)
                .body("quantity", equalTo(0))
                .body("reservedQuantity", equalTo(0));

        // Pagamento aprovado pelo gateway simulado.
        given().when().get("/api/orders/{id}/payment", orderId)
                .then().log().ifValidationFails().statusCode(200)
                .body("status", equalTo("APPROVED"))
                .body("amount", equalTo(30.00f));

        // Outbox: order.created, payment.requested e payment.approved publicados.
        var outboxRows = fixture.outboxRowsForAggregate(orderId);
        assertEquals(3, outboxRows.size(), "Eventos esperados no Outbox: " + outboxRows);
        assertEquals(Set.of("order.created", "payment.requested", "payment.approved"),
                outboxRows.stream().map(TestDataFixture.OutboxRow::eventType).collect(Collectors.toSet()));
        assertTrue(outboxRows.stream().allMatch(r -> r.status().equals("PUBLISHED") && r.publishedAt() != null),
                "Todos os eventos do agregado devem estar PUBLISHED: " + outboxRows);
        assertEquals(3, fixture.processedEventCountForAggregate(orderId));

        // Notificação por e-mail enfileirada e enviada pelo dispatcher (MockMailbox em testes).
        Awaitility.await("e-mail de confirmação enviado")
                .atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(200))
                .until(() -> mailboxSent(customerEmail, "Pagamento aprovado"));
        assertEquals(confirmedEmailsBefore + 1,
                fixture.emailCountToWithSubject(customerEmail, "Pagamento aprovado — pedido confirmado"));
    }

    private boolean mailboxSent(String to, String subjectPart) {
        for (Mail mail : mailbox.getMessagesSentTo(to)) {
            if (mail.getSubject() != null && mail.getSubject().contains(subjectPart)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void listagemPaginadaComOrdenacaoDeterministicaEFiltroPorStatus() {
        // Datas no futuro (2099) e status EXPIRED isolam estes três pedidos de
        // outros testes (que usam o ano corrente ou PENDING em 2100 no feed).
        String id1 = fixture.seedNonConfirmedOrder(OrderStatus.EXPIRED, "SUL", new BigDecimal("10.00"),
                Instant.parse("2099-01-01T00:00:01Z")).toString();
        String id2 = fixture.seedNonConfirmedOrder(OrderStatus.EXPIRED, "SUL", new BigDecimal("20.00"),
                Instant.parse("2099-01-01T00:00:02Z")).toString();
        String id3 = fixture.seedNonConfirmedOrder(OrderStatus.EXPIRED, "NORTE", new BigDecimal("30.00"),
                Instant.parse("2099-01-01T00:00:03Z")).toString();

        given().queryParam("status", "EXPIRED").queryParam("page", 0).queryParam("size", 3)
                .when().get("/api/orders")
                .then().statusCode(200)
                .body("page", equalTo(0))
                .body("size", equalTo(3))
                .body("content", hasSize(3))
                .body("content.id", contains(id3, id2, id1))
                .body("content.status", contains("EXPIRED", "EXPIRED", "EXPIRED"))
                .body("first", equalTo(true));

        // Pedidos EXPIRED não aparecem no filtro CONFIRMED.
        given().queryParam("status", "CONFIRMED").queryParam("size", 100)
                .when().get("/api/orders")
                .then().statusCode(200)
                .body("content.id", not(hasItem(id1)))
                .body("content.id", not(hasItem(id2)))
                .body("content.id", not(hasItem(id3)))
                .body("content.status", everyItem(equalTo("CONFIRMED")));

        // Página além do fim.
        given().queryParam("status", "EXPIRED").queryParam("size", 5).queryParam("page", 100000)
                .when().get("/api/orders")
                .then().statusCode(200)
                .body("content", empty())
                .body("first", equalTo(false))
                .body("last", equalTo(true));

        // Parâmetros inválidos.
        given().queryParam("status", "ENVIADO").when().get("/api/orders")
                .then().statusCode(400).body("code", equalTo("INVALID_PARAMETER"));
        given().queryParam("page", -1).when().get("/api/orders")
                .then().statusCode(400).body("code", equalTo("INVALID_PAGE"));
        given().queryParam("size", 101).when().get("/api/orders")
                .then().statusCode(400).body("code", equalTo("INVALID_PAGE_SIZE"));
        given().queryParam("page", "x").when().get("/api/orders")
                .then().statusCode(400).body("code", equalTo("INVALID_PARAMETER"));
    }

    @Test
    void validacoesECenariosDeErroNaCriacaoEConsulta() {
        String productId = createProduct("Produto Validação", "5.00", 2);

        long totalBefore = given().queryParam("size", 1).when().get("/api/orders")
                .then().statusCode(200).extract().jsonPath().getLong("totalElements");

        // Estoque insuficiente na pré-checagem -> 409 e nenhum pedido é criado.
        given().contentType(ContentType.JSON)
                .body(orderBody(productId, 3))
                .when().post("/api/orders")
                .then().statusCode(409)
                .body("code", equalTo("INSUFFICIENT_STOCK"))
                .body("message", containsString("Estoque insuficiente"))
                .body("requestId", notNullValue());

        long totalAfter = given().queryParam("size", 1).when().get("/api/orders")
                .then().statusCode(200).extract().jsonPath().getLong("totalElements");
        assertEquals(totalBefore, totalAfter, "Pedido com estoque insuficiente não deve ser persistido");

        // Produto repetido no mesmo pedido -> 400.
        given().contentType(ContentType.JSON)
                .body("""
                        {"region":"SUL","items":[
                          {"productId":"%s","quantity":1},
                          {"productId":"%s","quantity":1}
                        ]}
                        """.formatted(productId, productId))
                .when().post("/api/orders")
                .then().statusCode(400).body("code", equalTo("DUPLICATE_PRODUCT_ITEM"));

        // Produto inexistente -> 404.
        given().contentType(ContentType.JSON).body(orderBody(UUID.randomUUID().toString(), 1))
                .when().post("/api/orders")
                .then().statusCode(404).body("code", equalTo("PRODUCT_NOT_FOUND"));

        // Validação de campos e de itens aninhados.
        given().contentType(ContentType.JSON)
                .body("""
                        {"region":"","items":[{"productId":"%s","quantity":0}]}
                        """.formatted(productId))
                .when().post("/api/orders")
                .then().statusCode(400)
                .body("code", equalTo("VALIDATION_ERROR"))
                .body("details.field", hasItems("region", "items[0].quantity"));

        given().contentType(ContentType.JSON).body("{\"region\":\"SUL\",\"items\":[]}")
                .when().post("/api/orders")
                .then().statusCode(400)
                .body("code", equalTo("VALIDATION_ERROR"))
                .body("details.field", hasItem("items"));

        given().contentType(ContentType.JSON).body("{\"region\":\"SUL\"}")
                .when().post("/api/orders")
                .then().statusCode(400)
                .body("code", equalTo("VALIDATION_ERROR"))
                .body("details.field", hasItem("items"));

        // JSON malformado / UUID inválido no corpo.
        given().contentType(ContentType.JSON).body("{\"region\":")
                .when().post("/api/orders")
                .then().statusCode(400).body("code", equalTo("MALFORMED_REQUEST"));

        given().contentType(ContentType.JSON)
                .body("{\"region\":\"SUL\",\"items\":[{\"productId\":\"nao-e-uuid\",\"quantity\":1}]}")
                .when().post("/api/orders")
                .then().statusCode(400).body("code", equalTo("MALFORMED_REQUEST"));

        // Consulta de pedido inexistente e UUID inválido no path.
        given().when().get("/api/orders/{id}", UUID.randomUUID())
                .then().statusCode(404).body("code", equalTo("ORDER_NOT_FOUND"));
        given().when().get("/api/orders/abc")
                .then().statusCode(400).body("code", equalTo("INVALID_PARAMETER"));

        // Produto desativado não pode ser vendido -> 422.
        given().when().delete("/api/products/{id}", productId).then().statusCode(204);
        given().contentType(ContentType.JSON).body(orderBody(productId, 1))
                .when().post("/api/orders")
                .then().statusCode(422).body("code", equalTo("PRODUCT_INACTIVE"));
    }

    private String orderStatus(String orderId) {
        return given().when().get("/api/orders/{id}", orderId)
                .then().extract().path("status");
    }

    private static String orderBody(String productId, int quantity) {
        return """
                {"region":"SUL","items":[{"productId":"%s","quantity":%d}]}
                """.formatted(productId, quantity);
    }

    private static String createProduct(String name, String price, int initialStock) {
        String body = """
                {"name":"%s %s","category":"cat-pedidos","price":%s,"initialStock":%d}
                """.formatted(name, UUID.randomUUID().toString().substring(0, 8), price, initialStock);
        return given().contentType(ContentType.JSON).body(body)
                .when().post("/api/products")
                .then().statusCode(201)
                .extract().path("id");
    }
}
