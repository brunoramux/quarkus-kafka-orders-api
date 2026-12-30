package com.example.orders.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.scheduler.Scheduled;
import io.smallrye.reactive.messaging.MutinyEmitter;
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.reactive.messaging.Channel;
import org.eclipse.microprofile.reactive.messaging.Message;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Publicador do Outbox.
 *
 * <p>Fluxo de cada ciclo:
 * <ol>
 *   <li>reivindica um lote em transação curta ({@code PROCESSING} + lease);</li>
 *   <li>envia cada evento ao Kafka com chave = id do agregado (ordem por pedido)
 *       e aguarda o ack do broker;</li>
 *   <li>em transação curta, marca {@code PUBLISHED} ou devolve para
 *       {@code PENDING} com backoff exponencial.</li>
 * </ol>
 *
 * <p>Garantia: <b>at-least-once</b>. Se o processo cair depois do ack do Kafka e
 * antes de marcar {@code PUBLISHED}, o lease expira e o evento é reenviado.
 * O consumidor é idempotente por {@code eventId}.
 */
@ApplicationScoped
public class OutboxPublisher {

    private static final Logger LOG = Logger.getLogger(OutboxPublisher.class);

    private final OutboxRepository outboxRepository;
    private final OutboxConfig config;
    private final Clock clock;

    /**
     * Resolvidos sob demanda: o agendador pode disparar antes de o canal Kafka
     * estar conectado durante a inicialização. Sem eventos pendentes, nenhum
     * emissor é tocado; com eventos, a falha é tratada como indisponibilidade
     * temporária (backoff e nova tentativa).
     * Eventos cujo tipo começa com "payment." vão para payment-events-out;
     * os demais (order.*) vão para order-events-out.
     */
    private final Instance<MutinyEmitter<String>> orderEmitter;
    private final Instance<MutinyEmitter<String>> paymentEmitter;
    private final Counter publishedCounter;
    private final Counter failedCounter;

    /** Evita iniciar novos ciclos depois que o desligamento da aplicação começou. */
    private volatile boolean stopping;

    @Inject
    public OutboxPublisher(OutboxRepository outboxRepository,
                           OutboxConfig config,
                           Clock clock,
                           MeterRegistry meterRegistry,
                           @Channel("order-events-out") Instance<MutinyEmitter<String>> orderEmitter,
                           @Channel("payment-events-out") Instance<MutinyEmitter<String>> paymentEmitter) {
        this.outboxRepository = outboxRepository;
        this.config = config;
        this.clock = clock;
        this.orderEmitter = orderEmitter;
        this.paymentEmitter = paymentEmitter;
        this.publishedCounter = meterRegistry.counter("outbox.published");
        this.failedCounter = meterRegistry.counter("outbox.failed");
    }

    void onShutdown(@Observes ShutdownEvent event) {
        this.stopping = true;
    }

    @Scheduled(every = "${app.outbox.poll-interval}", delayed = "${app.outbox.initial-delay}",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void scheduledDispatch() {
        if (!config.publisherEnabled() || stopping) {
            return;
        }
        try {
            int published = dispatchPending();
            if (published > 0) {
                LOG.infof("Outbox: %d evento(s) publicado(s) no Kafka", published);
            }
        } catch (RuntimeException e) {
            if (stopping || isShutdownRelated(e)) {
                LOG.debug("Outbox: ciclo interrompido pelo desligamento da aplicação");
            } else {
                // O scheduler não deve morrer por causa de uma falha momentânea de banco.
                LOG.errorf(e, "Outbox: erro inesperado no ciclo de publicação");
            }
        }
    }

    /**
     * Executa um ciclo de publicação. Exposto publicamente para testes e para
     * disparo manual; o agendador chama o mesmo método.
     *
     * @return quantidade de eventos confirmados como publicados neste ciclo
     */
    public int dispatchPending() {
        if (!config.publisherEnabled() || stopping) {
            return 0;
        }
        Instant now = clock.instant();
        List<OutboxEvent> batch = outboxRepository.claimBatch(now, now.plus(config.lease()), config.batchSize());
        if (batch.isEmpty()) {
            return 0;
        }

        int published = 0;
        for (int i = 0; i < batch.size(); i++) {
            if (stopping) {
                // Os eventos restantes continuam PROCESSING e serão retomados
                // após o lease expirar na próxima execução.
                break;
            }
            OutboxEvent event = batch.get(i);
            try {
                send(event);
                outboxRepository.markPublished(event.id(), clock.instant());
                published++;
                publishedCounter.increment();
                LOG.infof("Outbox: evento publicado id=%s tipo=%s agregado=%s tentativa=%d",
                        event.id(), event.eventType(), event.aggregateId(), event.attempts() + 1);
            } catch (Exception e) {
                String error = describe(e);
                Instant failedAt = clock.instant();
                Instant nextAttemptAt = failedAt.plus(
                        OutboxBackoff.delayForFailure(event.attempts(), config.baseBackoff(), config.maxBackoff()));
                failedCounter.increment();
                safeMarkFailed(event.id(), error, nextAttemptAt);
                LOG.warnf("Outbox: falha ao publicar evento id=%s tentativa=%d; próxima tentativa em %s: %s",
                        event.id(), event.attempts() + 1, nextAttemptAt, error);

                // Os demais eventos do lote já estão PROCESSING. Devolvê-los agora
                // evita esperar o lease expirar; como o broker acabou de falhar,
                // não gastamos o timeout de envio em cada um.
                for (int j = i + 1; j < batch.size(); j++) {
                    OutboxEvent remaining = batch.get(j);
                    Instant remainingNext = clock.instant().plus(OutboxBackoff.delayForFailure(
                            remaining.attempts(), config.baseBackoff(), config.maxBackoff()));
                    safeMarkFailed(remaining.id(), "Não publicado: falha anterior no lote (" + error + ")", remainingNext);
                }
                break;
            }
        }
        return published;
    }

    private void send(OutboxEvent event) {
        Message<String> message = Message.of(event.payload())
                .addMetadata(OutgoingKafkaRecordMetadata.<String>builder()
                        .withKey(event.aggregateId())
                        .build());
        try {
            // MutinyEmitter.sendMessage só completa quando o Kafka confirma o registro
            // (write acknowledgement). O limite de tempo evita prender o publicador
            // indefinidamente com o broker indisponível.
            MutinyEmitter<String> emitter = event.eventType().startsWith("payment.")
                    ? paymentEmitter.get()
                    : orderEmitter.get();
            emitter.sendMessage(message).await().atMost(config.sendTimeout());
        } catch (RuntimeException e) {
            throw new IllegalStateException(
                    "Kafka não confirmou a mensagem em " + config.sendTimeout() + ": " + describe(e), e);
        }
    }

    private void safeMarkFailed(UUID id, String error, Instant nextAttemptAt) {
        try {
            outboxRepository.markFailed(id, error, nextAttemptAt);
        } catch (RuntimeException e) {
            // Se nem isso funcionar, o lease expira e o evento será reivindicado de novo.
            LOG.errorf(e, "Outbox: não foi possível registrar falha do evento id=%s; lease será retomado", id);
        }
    }

    private static boolean isShutdownRelated(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && (message.contains("EntityManagerFactory is closed")
                    || message.contains("Unable to find an EntityManagerFactory")
                    || message.contains("Error Occurred After Shutdown"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String describe(Throwable throwable) {
        if (throwable == null) {
            return "Erro desconhecido";
        }
        String message = throwable.getMessage();
        String type = throwable.getClass().getSimpleName();
        return message == null || message.isBlank() ? type : type + ": " + message;
    }
}
