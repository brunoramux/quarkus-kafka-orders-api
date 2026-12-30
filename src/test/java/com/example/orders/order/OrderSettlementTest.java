package com.example.orders.order;

import com.example.orders.order.event.OrderCreatedEvent;
import com.example.orders.order.event.OrderCreatedItem;
import com.example.orders.support.TestDataFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.smallrye.reactive.messaging.MutinyEmitter;
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata;
import jakarta.inject.Inject;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.reactive.messaging.Channel;
import org.eclipse.microprofile.reactive.messaging.Message;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes do consumidor de {@code order.created} e das regras de reserva de
 * estoque (idempotência, rejeição, duplicatas, concorrência e DLQ) usando
 * PostgreSQL e Kafka reais.
 *
 * <p>O publicador do Outbox é desligado neste perfil para que os testes
 * controlem o avanço do fluxo (a reserva não deve virar pagamento/confirmação
 * no meio das asserções). O fluxo completo até CONFIRMED é coberto em
 * {@link OrderFlowTest}.
 */
@QuarkusTest
@TestProfile(OrderSettlementTest.NoPublisherProfile.class)
@TestSecurity(user = "test-admin", roles = {"admin"})
class OrderSettlementTest {

    public static class NoPublisherProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("app.outbox.publisher-enabled", "false");
        }
    }

    @Inject
    OrderSettlementService settlementService;

    @Inject
    TestDataFixture fixture;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    @Channel("order-events-out")
    MutinyEmitter<String> emitter;

    @Test
    void eventoDuplicadoNoServicoNaoReservaEstoqueDuasVezes() {
        UUID productId = createProduct("10.00", 10);
        UUID orderId = fixture.seedPendingOrder(productId, new BigDecimal("5.00"), 3, "SUL");
        OrderCreatedEvent event = eventFor(orderId, productId, new BigDecimal("5.00"), 3);

        assertEquals(SettlementOutcome.PAYMENT_PENDING, settlementService.handle(event));
        assertEquals("PAYMENT_PENDING", orderStatus(orderId));
        assertEquals(10, quantityOf(productId), "Reserva não baixa o saldo físico");
        assertEquals(3, reservedOf(productId));
        assertEquals(7, availableOf(productId));
        assertEquals(1, fixture.processedEventCount(event.eventId()));
        assertEquals(2, fixture.orderHistoryCount(orderId), "PENDING -> PAYMENT_PENDING");

        // Reentrega exata do mesmo evento (mesmo eventId).
        assertEquals(SettlementOutcome.DUPLICATE, settlementService.handle(event));
        assertEquals("PAYMENT_PENDING", orderStatus(orderId));
        assertEquals(3, reservedOf(productId), "A reserva não pode ser duplicada");
        assertEquals(10, quantityOf(productId));
        assertEquals(1, fixture.processedEventCount(event.eventId()));
    }

    @Test
    void rejeitaSemReservarNenhumItemQuandoFaltaEstoque() {
        UUID productA = createProduct("5.00", 10);
        UUID productB = createProduct("4.00", 1);

        UUID orderId = fixture.seedPendingOrderWithItems(List.of(
                new TestDataFixture.ItemSeed(productA, new BigDecimal("5.00"), 2),
                new TestDataFixture.ItemSeed(productB, new BigDecimal("4.00"), 2)), "SUL");
        OrderCreatedEvent event = new OrderCreatedEvent(
                UUID.randomUUID(), orderId, "SUL", new BigDecimal("18.00"),
                List.of(new OrderCreatedItem(productA, 2, new BigDecimal("5.00")),
                        new OrderCreatedItem(productB, 2, new BigDecimal("4.00"))),
                Instant.now());

        assertEquals(SettlementOutcome.REJECTED, settlementService.handle(event));

        given().when().get("/api/orders/{id}", orderId)
                .then().statusCode(200)
                .body("status", equalTo("REJECTED"))
                .body("confirmedAt", equalTo(null))
                .body("rejectionReason", org.hamcrest.Matchers.containsString("Estoque insuficiente"));

        // Nenhum item pode ter sido reservado/baixado, nem o produto A, que tinha saldo suficiente.
        assertEquals(10, quantityOf(productA));
        assertEquals(0, reservedOf(productA), "Produto A não pode ser reservado em pedido rejeitado");
        assertEquals(1, quantityOf(productB));
        assertEquals(0, reservedOf(productB), "Produto B não pode ser reservado em pedido rejeitado");
        assertEquals(1, fixture.processedEventCount(event.eventId()));

        // A reentrega da rejeição também é idempotente.
        assertEquals(SettlementOutcome.DUPLICATE, settlementService.handle(event));
        assertEquals(0, reservedOf(productA));
        assertEquals(0, reservedOf(productB));
    }

    @Test
    void eventoDiferenteParaPedidoJaEmPagamentoNaoTemEfeito() {
        UUID productId = createProduct("3.00", 10);
        UUID orderId = fixture.seedPendingOrder(productId, new BigDecimal("3.00"), 2, "SUL");
        OrderCreatedEvent first = eventFor(orderId, productId, new BigDecimal("3.00"), 2);
        OrderCreatedEvent second = eventFor(orderId, productId, new BigDecimal("3.00"), 2);

        assertEquals(SettlementOutcome.PAYMENT_PENDING, settlementService.handle(first));
        assertEquals(2, reservedOf(productId));

        assertEquals(SettlementOutcome.ALREADY_SETTLED, settlementService.handle(second));
        assertEquals("PAYMENT_PENDING", orderStatus(orderId));
        assertEquals(2, reservedOf(productId), "Evento posterior não pode reservar de novo");
        assertEquals(10, quantityOf(productId));
        assertEquals(1, fixture.processedEventCount(first.eventId()));
        assertEquals(1, fixture.processedEventCount(second.eventId()));
    }

    @Test
    void duplicataEntreguePeloKafkaEhIdempotente() throws Exception {
        UUID productId = createProduct("2.50", 10);
        UUID orderId = fixture.seedPendingOrder(productId, new BigDecimal("2.50"), 4, "SUL");
        OrderCreatedEvent event = eventFor(orderId, productId, new BigDecimal("2.50"), 4);
        String payload = objectMapper.writeValueAsString(event);

        // Mesma chave (orderId) garante a mesma partição e, portanto, ordem de entrega.
        Message<String> message = Message.of(payload)
                .addMetadata(OutgoingKafkaRecordMetadata.<String>builder().withKey(orderId.toString()).build());
        emitter.sendMessage(message).await().atMost(Duration.ofSeconds(15));
        emitter.sendMessage(message).await().atMost(Duration.ofSeconds(15));

        Awaitility.await("primeira entrega processada pelo consumidor")
                .atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(200))
                .until(() -> "PAYMENT_PENDING".equals(orderStatus(orderId)) && reservedOf(productId) == 4);

        // Dá tempo para a segunda entrega ser consumida e confirma que nada mudou.
        Thread.sleep(1_500);

        assertEquals("PAYMENT_PENDING", orderStatus(orderId));
        assertEquals(4, reservedOf(productId), "A cópia da mensagem não pode reservar estoque novamente");
        assertEquals(10, quantityOf(productId));
        assertEquals(1, fixture.processedEventCount(event.eventId()));
    }

    @Test
    void reservasConcorrentesNaoVendemMaisDoQueOEstoqueDisponivel() throws Exception {
        UUID productId = createProduct("7.00", 5);
        // Dois pedidos de 4 unidades criados sem pré-checagem (simula a corrida real).
        UUID order1 = fixture.seedPendingOrder(productId, new BigDecimal("7.00"), 4, "SUL");
        UUID order2 = fixture.seedPendingOrder(productId, new BigDecimal("7.00"), 4, "SUL");
        OrderCreatedEvent event1 = eventFor(order1, productId, new BigDecimal("7.00"), 4);
        OrderCreatedEvent event2 = eventFor(order2, productId, new BigDecimal("7.00"), 4);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<SettlementOutcome> task1 = () -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return settlementService.handle(event1);
            };
            Callable<SettlementOutcome> task2 = () -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return settlementService.handle(event2);
            };
            Future<SettlementOutcome> future1 = pool.submit(task1);
            Future<SettlementOutcome> future2 = pool.submit(task2);
            assertTrue(ready.await(10, TimeUnit.SECONDS), "As duas threads deveriam estar prontas");
            start.countDown();

            SettlementOutcome outcome1 = future1.get(20, TimeUnit.SECONDS);
            SettlementOutcome outcome2 = future2.get(20, TimeUnit.SECONDS);

            // O lock pessimista serializa as duas reservas: uma fica aguardando pagamento, a outra é rejeitada.
            assertEquals(Set.of(SettlementOutcome.PAYMENT_PENDING, SettlementOutcome.REJECTED), Set.of(outcome1, outcome2));
            assertEquals(4, reservedOf(productId), "Apenas um pedido de 4 unidades pode reservar");
            assertEquals(5, quantityOf(productId), "Reserva não altera o saldo físico");
            assertEquals(1, availableOf(productId), "Disponível final deve ser 5 - 4 = 1, nunca negativo");
            assertEquals(Set.of("PAYMENT_PENDING", "REJECTED"), Set.of(orderStatus(order1), orderStatus(order2)));
            assertEquals(1, fixture.processedEventCount(event1.eventId()));
            assertEquals(1, fixture.processedEventCount(event2.eventId()));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void payloadInvalidoVaiParaDlqAposAsTentativas() {
        String marker = "payload-invalido-" + UUID.randomUUID();

        // Envia diretamente ao canal de saída (mesmo tópico order-events), simulando um produtor externo.
        emitter.send(marker).await().atMost(Duration.ofSeconds(15));

        String bootstrapServers = ConfigProvider.getConfig().getValue("kafka.bootstrap.servers", String.class);
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "dlq-test-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

        ConsumerRecord<String, String> dlqRecord = null;
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of("order-events-dlq"));
            while (System.nanoTime() < deadline && dlqRecord == null) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (record.value() != null && record.value().contains(marker)) {
                        dlqRecord = record;
                        break;
                    }
                }
            }
        }

        assertNotNull(dlqRecord, "A mensagem inválida deveria ter sido publicada em order-events-dlq");
        assertTrue(dlqRecord.value().contains(marker), "O payload original deve ser preservado na DLQ");
        assertEquals("order-events", headerValue(dlqRecord, "dead-letter-topic"));
        assertNotNull(headerValue(dlqRecord, "dead-letter-reason"), "A DLQ deve registrar o motivo da falha");
    }

    // ------------------------------------------------------------------
    // Apoio
    // ------------------------------------------------------------------

    private UUID createProduct(String price, int stock) {
        String body = """
                {"name":"Produto %s","category":"cat-reserva","price":%s,"initialStock":%d}
                """.formatted(UUID.randomUUID().toString().substring(0, 8), price, stock);
        String id = given().contentType(ContentType.JSON).body(body)
                .when().post("/api/products")
                .then().statusCode(201)
                .extract().path("id");
        return UUID.fromString(id);
    }

    private static OrderCreatedEvent eventFor(UUID orderId, UUID productId, BigDecimal unitPrice, int quantity) {
        BigDecimal total = unitPrice.multiply(BigDecimal.valueOf(quantity));
        return new OrderCreatedEvent(
                UUID.randomUUID(), orderId, "SUL", total,
                List.of(new OrderCreatedItem(productId, quantity, unitPrice)),
                Instant.now());
    }

    private String orderStatus(UUID orderId) {
        return fixture.orderStatus(orderId);
    }

    private int quantityOf(UUID productId) {
        return given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200).extract().path("quantity");
    }

    private int reservedOf(UUID productId) {
        return given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200).extract().path("reservedQuantity");
    }

    private int availableOf(UUID productId) {
        return given().when().get("/api/products/{id}/stock", productId)
                .then().statusCode(200).extract().path("availableQuantity");
    }

    private static String headerValue(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null || header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
