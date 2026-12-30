package com.example.orders.messaging;

import com.example.orders.order.event.OrderCreatedEvent;
import com.example.orders.order.event.OrderCreatedItem;
import com.example.orders.support.TestDataFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Replay administrativo de DLQ: um evento válido que caiu em
 * {@code order-events-dlq} é republicado uma única vez no tópico original e
 * segue o fluxo normal até a confirmação do pedido.
 */
@QuarkusTest
@TestProfile(DlqReplayTest.IsolatedKafkaProfile.class)
@TestSecurity(user = "test-admin", roles = {"admin"})
class DlqReplayTest {

    public static class IsolatedKafkaProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.kafka.devservices.shared", "false");
        }
    }

    @Inject
    TestDataFixture fixture;

    @Inject
    ObjectMapper objectMapper;

    @Test
    void republicaRegistroDaDlqUmaUnicaVezESegueOFluxo() throws Exception {
        UUID productId = createProduct("3.00", 5);
        UUID orderId = fixture.seedPendingOrder(productId, new BigDecimal("3.00"), 2, "SUL");
        UUID eventId = UUID.randomUUID();
        OrderCreatedEvent event = new OrderCreatedEvent(eventId, orderId, "SUL", new BigDecimal("6.00"),
                List.of(new OrderCreatedItem(productId, 2, new BigDecimal("3.00"))), Instant.now());
        String payload = objectMapper.writeValueAsString(event);

        // Simula um evento válido que acabou na DLQ (ex.: falha transitória após esgotar retries).
        sendToDlq(orderId.toString(), payload);

        given().queryParam("sourceTopic", "order-events-dlq").queryParam("limit", 10)
                .when().post("/api/admin/dlq/replay")
                .then().statusCode(200)
                .body("sourceTopic", equalTo("order-events-dlq"))
                .body("replayed", equalTo(1));

        Awaitility.await("pedido confirmado após replay da DLQ")
                .atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(250))
                .until(() -> "CONFIRMED".equals(fixture.orderStatus(orderId)));
        assertEquals(1, fixture.processedEventCount(eventId));
        given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200)
                .body("quantity", equalTo(3))
                .body("reservedQuantity", equalTo(0));

        // O offset já replayed não é reenviado numa segunda chamada idempotente.
        given().queryParam("sourceTopic", "order-events-dlq").queryParam("limit", 10)
                .when().post("/api/admin/dlq/replay")
                .then().statusCode(200)
                .body("replayed", equalTo(0));
        assertEquals(1, fixture.processedEventCount(eventId));
    }

    @Test
    void topicInvalidoERejeitado() {
        given().queryParam("sourceTopic", "topico-qualquer").queryParam("limit", 10)
                .when().post("/api/admin/dlq/replay")
                .then().statusCode(400).body("code", equalTo("INVALID_DLQ_TOPIC"));
    }

    private void sendToDlq(String key, String payload) throws Exception {
        String bootstrap = ConfigProvider.getConfig().getValue("kafka.bootstrap.servers", String.class);
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            producer.send(new ProducerRecord<>("order-events-dlq", key, payload)).get(10, TimeUnit.SECONDS);
        }
    }

    private UUID createProduct(String price, int stock) {
        String body = """
                {"name":"Produto %s","category":"cat-dlq","price":%s,"initialStock":%d}
                """.formatted(UUID.randomUUID().toString().substring(0, 8), price, stock);
        String id = given().contentType(ContentType.JSON).body(body)
                .when().post("/api/products")
                .then().statusCode(201).extract().path("id");
        return UUID.fromString(id);
    }
}
