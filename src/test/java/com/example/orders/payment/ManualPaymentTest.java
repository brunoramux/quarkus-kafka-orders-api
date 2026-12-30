package com.example.orders.payment;

import com.example.orders.order.OrderExpiryService;
import com.example.orders.support.TestDataFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Pagamentos com o gateway simulado em modo manual (sem aprovação automática):
 * o pedido fica PAYMENT_PENDING até um webhook assinado, cancelamento ou
 * expiração da reserva. Cobre também assinatura inválida e idempotência.
 */
@QuarkusTest
@TestProfile(ManualPaymentTest.ManualPaymentProfile.class)
@TestSecurity(user = "test-admin", roles = {"admin"})
class ManualPaymentTest {

    public static class ManualPaymentProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("app.payment.mock-auto-approve", "false");
        }
    }

    @Inject
    TestDataFixture fixture;

    @Inject
    OrderExpiryService expiryService;

    @Inject
    @ConfigProperty(name = "app.payment.webhook-secret")
    String webhookSecret;

    @Test
    void webhookAprovadoConfirmaPedidoEConsomeReserva() {
        UUID productId = createProduct("12.00", 10);
        String orderId = createOrder(productId, 3);
        PaymentSnapshot payment = awaitPendingPayment(orderId);

        // Assinatura inválida é rejeitada sem efeito.
        String approveBody = webhookBody(payment.id(), "APPROVED", "tx-approve-1", null);
        given().contentType(ContentType.JSON).header("X-Signature", "assinatura-errada").body(approveBody)
                .when().post("/api/payments/webhook")
                .then().statusCode(401).body("code", equalTo("INVALID_SIGNATURE"));
        assertEquals("PENDING", paymentStatus(orderId));

        // Webhook válido aprova o pagamento e publica payment.approved.
        given().contentType(ContentType.JSON).header("X-Signature", sign(approveBody)).body(approveBody)
                .when().post("/api/payments/webhook")
                .then().statusCode(200)
                .body("status", equalTo("APPROVED"))
                .body("gatewayTransactionId", equalTo("tx-approve-1"));

        Awaitility.await("pedido confirmado após pagamento aprovado")
                .atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200))
                .until(() -> "CONFIRMED".equals(fixture.orderStatus(UUID.fromString(orderId))));

        given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200)
                .body("quantity", equalTo(7))
                .body("reservedQuantity", equalTo(0))
                .body("availableQuantity", equalTo(7));

        // Reentrega do mesmo webhook é idempotente.
        given().contentType(ContentType.JSON).header("X-Signature", sign(approveBody)).body(approveBody)
                .when().post("/api/payments/webhook")
                .then().statusCode(200).body("status", equalTo("APPROVED"));

        // Resultado conflitante para pagamento já finalizado -> 409.
        String declineBody = webhookBody(payment.id(), "DECLINED", null, "tarde demais");
        given().contentType(ContentType.JSON).header("X-Signature", sign(declineBody)).body(declineBody)
                .when().post("/api/payments/webhook")
                .then().statusCode(409).body("code", equalTo("PAYMENT_ALREADY_FINAL"));

        // Histórico: PENDING -> PAYMENT_PENDING -> CONFIRMED.
        given().when().get("/api/orders/{id}/history", orderId)
                .then().statusCode(200)
                .body("toStatus", org.hamcrest.Matchers.contains("PENDING", "PAYMENT_PENDING", "CONFIRMED"));
    }

    @Test
    void webhookRecusadoRejeitaPedidoELiberaReservaSemBaixarEstoque() {
        UUID productId = createProduct("9.00", 10);
        String orderId = createOrder(productId, 4);
        PaymentSnapshot payment = awaitPendingPayment(orderId);

        String declineBody = webhookBody(payment.id(), "DECLINED", null, "Cartão recusado pelo emissor");
        given().contentType(ContentType.JSON).header("X-Signature", sign(declineBody)).body(declineBody)
                .when().post("/api/payments/webhook")
                .then().statusCode(200)
                .body("status", equalTo("DECLINED"))
                .body("failureReason", equalTo("Cartão recusado pelo emissor"));

        Awaitility.await("pedido rejeitado após pagamento recusado")
                .atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200))
                .until(() -> "REJECTED".equals(fixture.orderStatus(UUID.fromString(orderId))));

        given().when().get("/api/orders/{id}", orderId)
                .then().statusCode(200)
                .body("status", equalTo("REJECTED"))
                .body("rejectionReason", containsString("Cartão recusado pelo emissor"));

        // Reserva liberada, saldo físico intacto.
        given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200)
                .body("quantity", equalTo(10))
                .body("reservedQuantity", equalTo(0))
                .body("availableQuantity", equalTo(10));
    }

    @Test
    void cancelamentoEnquantoAguardaPagamentoLiberaReservaECancelaCobranca() {
        UUID productId = createProduct("6.00", 10);
        String orderId = createOrder(productId, 2);
        PaymentSnapshot payment = awaitPendingPayment(orderId);

        given().queryParam("reason", "Desisti da compra")
                .when().post("/api/orders/{id}/cancel", orderId)
                .then().statusCode(200)
                .body("status", equalTo("CANCELLED"));

        given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200)
                .body("quantity", equalTo(10))
                .body("reservedQuantity", equalTo(0))
                .body("availableQuantity", equalTo(10));

        Awaitility.await("cobrança pendente cancelada")
                .atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200))
                .until(() -> "CANCELLED".equals(paymentStatus(orderId)));

        // Webhook atrasado não altera um pedido já cancelado (pagamento já está CANCELLED).
        String approveBody = webhookBody(payment.id(), "APPROVED", "tx-atrasado", null);
        given().contentType(ContentType.JSON).header("X-Signature", sign(approveBody)).body(approveBody)
                .when().post("/api/payments/webhook")
                .then().statusCode(409);

        assertEquals("CANCELLED", fixture.orderStatus(UUID.fromString(orderId)));
        given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200).body("quantity", equalTo(10)).body("reservedQuantity", equalTo(0));
    }

    @Test
    void expiracaoDaReservaMarcaPedidoExpiradoELiberaEstoque() {
        UUID productId = createProduct("8.00", 10);
        String orderId = createOrder(productId, 5);
        awaitPendingPayment(orderId);

        // Simula o vencimento do prazo de pagamento/reserva.
        fixture.expireReservationsForOrder(UUID.fromString(orderId), Instant.now().minusSeconds(5));
        int expired = expiryService.expireOverdue(50);
        assertEquals(1, expired);
        assertEquals("EXPIRED", fixture.orderStatus(UUID.fromString(orderId)));

        given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200)
                .body("quantity", equalTo(10))
                .body("reservedQuantity", equalTo(0))
                .body("availableQuantity", equalTo(10));

        Awaitility.await("cobrança pendente cancelada após expiração")
                .atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200))
                .until(() -> "CANCELLED".equals(paymentStatus(orderId)));

        // Expirar de novo não tem efeito (reservas já liberadas).
        assertEquals(0, expiryService.expireOverdue(50));
    }

    // ------------------------------------------------------------------

    private record PaymentSnapshot(String id) {
    }

    private UUID createProduct(String price, int stock) {
        String body = """
                {"name":"Produto %s","category":"cat-pagamentos","price":%s,"initialStock":%d}
                """.formatted(UUID.randomUUID().toString().substring(0, 8), price, stock);
        String id = given().contentType(ContentType.JSON).body(body)
                .when().post("/api/products")
                .then().statusCode(201).extract().path("id");
        return UUID.fromString(id);
    }

    private String createOrder(UUID productId, int quantity) {
        String body = """
                {"region":"SUL","items":[{"productId":"%s","quantity":%d}]}
                """.formatted(productId, quantity);
        return given().contentType(ContentType.JSON).body(body)
                .when().post("/api/orders")
                .then().statusCode(201).extract().path("id");
    }

    private PaymentSnapshot awaitPendingPayment(String orderId) {
        Awaitility.await("pedido em PAYMENT_PENDING com cobrança PENDING")
                .atMost(Duration.ofSeconds(25)).pollInterval(Duration.ofMillis(250))
                .until(() -> "PAYMENT_PENDING".equals(fixture.orderStatus(UUID.fromString(orderId)))
                        && "PENDING".equals(paymentStatus(orderId)));
        Response payment = given().when().get("/api/orders/{id}/payment", orderId);
        payment.then().statusCode(200).body("status", equalTo("PENDING"));
        PaymentSnapshot snapshot = new PaymentSnapshot(payment.path("id"));
        assertNotNull(snapshot.id());
        return snapshot;
    }

    private String paymentStatus(String orderId) {
        Response response = given().when().get("/api/orders/{id}/payment", orderId);
        if (response.statusCode() != 200) {
            return null;
        }
        return response.path("status");
    }

    private String webhookBody(String paymentId, String status, String transactionId, String reason) {
        String tx = transactionId == null ? "null" : "\"" + transactionId + "\"";
        String failure = reason == null ? "null" : "\"" + reason + "\"";
        return """
                {"paymentId":"%s","status":"%s","gatewayTransactionId":%s,"reason":%s}
                """.formatted(paymentId, status, tx, failure);
    }

    private String sign(String body) {
        return WebhookSignatures.sign(webhookSecret, body);
    }
}
