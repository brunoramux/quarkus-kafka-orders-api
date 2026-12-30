package com.example.orders.payment;

import com.example.orders.audit.AuditService;
import com.example.orders.messaging.ProcessedEventRepository;
import com.example.orders.outbox.OutboxWriter;
import com.example.orders.payment.dto.PaymentResponse;
import com.example.orders.messaging.event.PaymentRequestedEvent;
import com.example.orders.messaging.event.PaymentResultEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Cobranças. O gateway é simulado: com {@code app.payment.mock-auto-approve=true}
 * o próprio consumidor de {@code payment.requested} aprova imediatamente; com
 * {@code false}, o pagamento fica PENDING até um webhook assinado. O resultado
 * (aprovado/recusado) é publicado no Outbox na mesma transação da mudança de
 * estado do pagamento.
 */
@ApplicationScoped
public class PaymentService {

    public static final String CONSUMER_NAME = "payment-requested";

    private static final Logger LOG = Logger.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final ProcessedEventRepository processedEvents;
    private final OutboxWriter outboxWriter;
    private final AuditService audit;
    private final Clock clock;
    private final boolean mockAutoApprove;
    private final String provider;
    private final Counter approvedCounter;
    private final Counter declinedCounter;

    @Inject
    public PaymentService(PaymentRepository payments,
                          ProcessedEventRepository processedEvents,
                          OutboxWriter outboxWriter,
                          AuditService audit,
                          Clock clock,
                          MeterRegistry meterRegistry,
                          @ConfigProperty(name = "app.payment.mock-auto-approve") boolean mockAutoApprove,
                          @ConfigProperty(name = "app.payment.provider", defaultValue = "mock") String provider) {
        this.payments = payments;
        this.processedEvents = processedEvents;
        this.outboxWriter = outboxWriter;
        this.audit = audit;
        this.clock = clock;
        this.mockAutoApprove = mockAutoApprove;
        this.provider = provider;
        this.approvedCounter = meterRegistry.counter("payments.processed", "result", "approved");
        this.declinedCounter = meterRegistry.counter("payments.processed", "result", "declined");
    }

    /** Cria a cobrança de um pedido (idempotente por eventId e por orderId). */
    @Transactional
    public void handleRequested(PaymentRequestedEvent event) {
        Instant now = clock.instant();
        if (!processedEvents.tryMarkProcessed(event.eventId(), CONSUMER_NAME, now)) {
            LOG.infof("payment.requested duplicado ignorado eventId=%s pedidoId=%s", event.eventId(), event.orderId());
            return;
        }
        if (payments.findByOrderId(event.orderId()).isPresent()) {
            LOG.infof("Pagamento já existe para o pedido %s; ignorando payment.requested", event.orderId());
            return;
        }
        Payment payment = Payment.pending(UUID.randomUUID(), event.orderId(), event.customerId(),
                event.amount(), provider, now);
        payments.persist(payment);
        audit.record("system", "payment", "PAYMENT_CREATED", "payment", payment.getId().toString(), null,
                Map.of("orderId", event.orderId().toString(), "amount", event.amount().toPlainString()));

        if (mockAutoApprove) {
            applyResultAndPublish(payment, true, "mock-" + payment.getId(), null, now);
        }
    }

    /**
     * Aplica o resultado recebido do gateway/webhook. Idempotente para o mesmo
     * resultado; retorna 409 se o pagamento já tiver outro resultado final.
     */
    @Transactional
    public PaymentResponse applyWebhookResult(UUID paymentId, boolean approved, String transactionId, String reason) {
        Payment payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new com.example.orders.common.error.NotFoundException(
                        "PAYMENT_NOT_FOUND", "Pagamento não encontrado: " + paymentId));
        Instant now = clock.instant();
        boolean changed;
        try {
            changed = payment.applyResult(approved, transactionId, reason, now);
        } catch (IllegalStateException e) {
            throw new com.example.orders.common.error.ConflictException("PAYMENT_ALREADY_FINAL",
                    "Pagamento já foi finalizado com outro resultado.");
        }
        if (changed) {
            publishResult(payment, approved, now);
            audit.record("system", "payment-webhook", approved ? "PAYMENT_APPROVED" : "PAYMENT_DECLINED",
                    "payment", payment.getId().toString(), null,
                    Map.of("orderId", payment.getOrderId().toString()));
        }
        return toResponse(payment);
    }

    /** Cancela um pagamento ainda pendente (pedido cancelado ou expirado). */
    @Transactional
    public void cancelPendingForOrder(UUID orderId, String reason) {
        Payment payment = payments.findByOrderId(orderId).orElse(null);
        if (payment == null) {
            return;
        }
        Instant now = clock.instant();
        if (payment.cancel(now)) {
            audit.record("system", "payment", "PAYMENT_CANCELLED", "payment", payment.getId().toString(), null,
                    Map.of("orderId", orderId.toString(), "reason", reason == null ? "" : reason));
        }
    }

    public Optional<PaymentResponse> findByOrderId(UUID orderId) {
        return payments.findByOrderId(orderId).map(PaymentService::toResponse);
    }

    private void applyResultAndPublish(Payment payment, boolean approved, String transactionId, String reason, Instant now) {
        payment.applyResult(approved, transactionId, reason, now);
        publishResult(payment, approved, now);
    }

    private void publishResult(Payment payment, boolean approved, Instant now) {
        UUID eventId = UUID.randomUUID();
        PaymentResultEvent event = approved
                ? PaymentResultEvent.approved(eventId, payment.getOrderId(), payment.getId(), now)
                : PaymentResultEvent.declined(eventId, payment.getOrderId(), payment.getId(),
                payment.getFailureReason(), now);
        outboxWriter.enqueue(eventId, "Payment", payment.getOrderId().toString(), event.eventType(), event, now);
        if (approved) {
            approvedCounter.increment();
        } else {
            declinedCounter.increment();
        }
        LOG.infof("Pagamento %s paymentId=%s orderId=%s", approved ? "aprovado" : "recusado",
                payment.getId(), payment.getOrderId());
    }

    public static PaymentResponse toResponse(Payment payment) {
        return new PaymentResponse(payment.getId(), payment.getOrderId(), payment.getAmount(), payment.getStatus(),
                payment.getProvider(), payment.getGatewayTransactionId(), payment.getFailureReason(),
                payment.getCreatedAt(), payment.getUpdatedAt(), payment.getProcessedAt());
    }
}
