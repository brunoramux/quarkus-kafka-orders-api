package com.example.orders.outbox;

import com.example.orders.support.TestDataFixture;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Valida as transições de estado do Outbox no PostgreSQL: reivindicação com
 * lease, recuperação após expiração do lease, falha com backoff e confirmação.
 * Os horários usados ficam no futuro para não concorrer com o agendador real.
 */
@QuarkusTest
class OutboxRepositoryTest {

    private static final Duration LEASE = Duration.ofSeconds(30);

    @Inject
    OutboxRepository outboxRepository;

    @Inject
    OutboxConfig config;

    @Inject
    TestDataFixture fixture;

    @Test
    void reivindicaComLeaseRecuperaAposExpiracaoEFalhaComBackoff() {
        Instant t0 = Instant.now().plus(Duration.ofDays(2)).truncatedTo(ChronoUnit.MILLIS);
        String aggregateId = "agg-" + UUID.randomUUID();
        UUID id = fixture.insertOutboxRow("test.event", aggregateId, "{\"eventId\":\"e-1\",\"valor\":42}", t0);

        // Antes de available_at não é elegível.
        assertFalse(claimIds(t0.minusMillis(1), t0.minusMillis(1).plus(LEASE)).contains(id));

        // Em available_at é reivindicado e vira PROCESSING com lease.
        List<OutboxEvent> firstClaim = outboxRepository.claimBatch(t0, t0.plus(LEASE), 20);
        OutboxEvent claimed = firstClaim.stream().filter(event -> event.id().equals(id)).findFirst().orElseThrow();
        assertEquals("Test", claimed.aggregateType());
        assertEquals(aggregateId, claimed.aggregateId());
        assertEquals("test.event", claimed.eventType());
        assertEquals(0, claimed.attempts());
        assertEquals(t0, claimed.createdAt());
        assertTrue(claimed.payload().contains("\"valor\""), "Payload deve ser lido do jsonb como texto: " + claimed.payload());

        TestDataFixture.OutboxRow processing = fixture.outboxRow(id);
        assertEquals("PROCESSING", processing.status());
        assertEquals(t0.plus(LEASE), processing.lockedUntil());

        // Enquanto o lease está válido, outro ciclo não reivindica o mesmo evento.
        assertFalse(claimIds(t0, t0.plus(LEASE)).contains(id));
        assertFalse(claimIds(t0.plus(LEASE), t0.plus(LEASE.multipliedBy(2))).contains(id),
                "O lease ainda vale exatamente em locked_until (a condição é locked_until < now)");

        // Lease expirado: o evento é recuperado (simula queda do publicador após a reivindicação).
        Instant afterLease = t0.plus(LEASE).plusMillis(1);
        List<OutboxEvent> recovered = outboxRepository.claimBatch(afterLease, afterLease.plus(LEASE), 20);
        OutboxEvent recoveredEvent = recovered.stream().filter(event -> event.id().equals(id)).findFirst().orElseThrow();
        assertEquals(0, recoveredEvent.attempts(), "A recuperação de lease não conta como tentativa de envio");
        assertEquals("PROCESSING", fixture.outboxRow(id).status());
        assertEquals(afterLease.plus(LEASE), fixture.outboxRow(id).lockedUntil());

        // Falha ao publicar: o publicador calcula o backoff e o repositório
        // persiste available_at = agora + backoff (aqui: primeira falha -> base).
        Instant failedAt = afterLease.plusSeconds(1);
        Instant expectedNextAttempt = failedAt.plus(OutboxBackoff.delayForFailure(0, config.baseBackoff(), config.maxBackoff()));
        assertTrue(outboxRepository.markFailed(id, "Kafka indisponível: timeout", expectedNextAttempt));
        TestDataFixture.OutboxRow failed = fixture.outboxRow(id);
        assertEquals("PENDING", failed.status());
        assertEquals(1, failed.attempts());
        assertEquals("Kafka indisponível: timeout", failed.lastError());
        assertNull(failed.lockedUntil());
        assertNull(failed.publishedAt());
        assertEquals(expectedNextAttempt, failed.availableAt());
        assertEquals(failedAt.plus(config.baseBackoff()), failed.availableAt());

        // Antes do backoff não é reivindicado; no instante calculado, sim.
        assertFalse(claimIds(expectedNextAttempt.minusMillis(1), expectedNextAttempt.plus(LEASE)).contains(id));
        List<OutboxEvent> retry = outboxRepository.claimBatch(expectedNextAttempt, expectedNextAttempt.plus(LEASE), 20);
        OutboxEvent retried = retry.stream().filter(event -> event.id().equals(id)).findFirst().orElseThrow();
        assertEquals(1, retried.attempts());

        // Segunda falha: backoff dobra (2 * base).
        Instant failedAgainAt = expectedNextAttempt.plusMillis(10);
        Instant secondNextAttempt = failedAgainAt.plus(
                OutboxBackoff.delayForFailure(1, config.baseBackoff(), config.maxBackoff()));
        assertTrue(outboxRepository.markFailed(id, "Kafka indisponível: timeout 2", secondNextAttempt));
        TestDataFixture.OutboxRow failedAgain = fixture.outboxRow(id);
        assertEquals(2, failedAgain.attempts());
        assertEquals(failedAgainAt.plus(config.baseBackoff().multipliedBy(2)), failedAgain.availableAt());

        // Sucesso: PUBLISHED com published_at e sem erro pendente.
        Instant thirdAttempt = failedAgain.availableAt();
        assertTrue(claimIds(thirdAttempt, thirdAttempt.plus(LEASE)).contains(id));
        Instant publishedAt = thirdAttempt.plusMillis(5);
        assertTrue(outboxRepository.markPublished(id, publishedAt));
        TestDataFixture.OutboxRow published = fixture.outboxRow(id);
        assertEquals("PUBLISHED", published.status());
        assertEquals(2, published.attempts());
        assertEquals(publishedAt, published.publishedAt());
        assertNull(published.lockedUntil());
        assertNull(published.lastError());

        // Evento publicado não é mais reivindicado nem alterado.
        assertFalse(claimIds(thirdAttempt.plusSeconds(3600), thirdAttempt.plusSeconds(3600).plus(LEASE)).contains(id));
        assertFalse(outboxRepository.markPublished(id, publishedAt.plusSeconds(1)));
        assertFalse(outboxRepository.markFailed(id, "não deveria mudar", publishedAt.plusSeconds(1)));
        assertEquals("PUBLISHED", fixture.outboxRow(id).status());
    }

    @Test
    void erroMuitoLongoEhTruncadoEmMilCaracteres() {
        Instant t0 = Instant.now().plus(Duration.ofDays(3)).truncatedTo(ChronoUnit.MILLIS);
        UUID id = fixture.insertOutboxRow("test.event", "agg-" + UUID.randomUUID(), "{\"ok\":true}", t0);
        assertTrue(claimIds(t0, t0.plus(LEASE)).contains(id));

        outboxRepository.markFailed(id, "x".repeat(2500), t0.plusSeconds(1));

        TestDataFixture.OutboxRow row = fixture.outboxRow(id);
        assertNotNull(row.lastError());
        assertEquals(1000, row.lastError().length());
    }

    private List<UUID> claimIds(Instant now, Instant lockedUntil) {
        return outboxRepository.claimBatch(now, lockedUntil, 20).stream().map(OutboxEvent::id).toList();
    }
}
