package com.example.orders.order;

import com.example.orders.audit.AuditService;
import com.example.orders.customer.Customer;
import com.example.orders.customer.CustomerRepository;
import com.example.orders.inventory.InventoryService;
import com.example.orders.messaging.ProcessedEventRepository;
import com.example.orders.notification.EmailOutboxWriter;
import com.example.orders.messaging.event.PaymentResultEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

/**
 * Aplica o resultado do pagamento ao pedido, de forma idempotente:
 * aprovado → consome reservas e confirma; recusado → libera reservas e rejeita.
 * Se o pedido já saiu de PAYMENT_PENDING (cancelado/expirado), o resultado é
 * registrado como processado e ignorado (sem efeito colateral).
 */
@ApplicationScoped
public class OrderPaymentResultService {

    public static final String CONSUMER_NAME = "order-payment-result";

    private static final Logger LOG = Logger.getLogger(OrderPaymentResultService.class);

    private final OrderRepository orders;
    private final InventoryService inventoryService;
    private final ProcessedEventRepository processedEvents;
    private final CustomerRepository customers;
    private final EmailOutboxWriter emailOutboxWriter;
    private final AuditService audit;
    private final Clock clock;
    private final Counter ordersConfirmed;
    private final Counter ordersRejected;

    @Inject
    public OrderPaymentResultService(OrderRepository orders,
                                     InventoryService inventoryService,
                                     ProcessedEventRepository processedEvents,
                                     CustomerRepository customers,
                                     EmailOutboxWriter emailOutboxWriter,
                                     AuditService audit,
                                     Clock clock,
                                     MeterRegistry meterRegistry) {
        this.orders = orders;
        this.inventoryService = inventoryService;
        this.processedEvents = processedEvents;
        this.customers = customers;
        this.emailOutboxWriter = emailOutboxWriter;
        this.audit = audit;
        this.clock = clock;
        this.ordersConfirmed = meterRegistry.counter("orders.confirmed");
        this.ordersRejected = meterRegistry.counter("orders.rejected", "reason", "payment");
    }

    @Transactional
    public PaymentResultOutcome handle(PaymentResultEvent event) {
        Instant now = clock.instant();

        if (!processedEvents.tryMarkProcessed(event.eventId(), CONSUMER_NAME, now)) {
            LOG.infof("Evento de pagamento duplicado ignorado eventId=%s pedidoId=%s", event.eventId(), event.orderId());
            return PaymentResultOutcome.DUPLICATE;
        }

        Order order = orders.findByIdForUpdate(event.orderId())
                .orElseThrow(() -> new IllegalStateException("Pedido não encontrado para pagamento: " + event.orderId()));
        if (order.getStatus() != OrderStatus.PAYMENT_PENDING) {
            LOG.infof("Resultado de pagamento eventId=%s ignorado: pedido id=%s está %s",
                    event.eventId(), order.getId(), order.getStatus());
            return PaymentResultOutcome.IGNORED;
        }
        Customer customer = customers.findById(order.getCustomerId());

        if ("APPROVED".equals(event.status())) {
            inventoryService.consumeReservations(order.getId(), now);
            order.confirm("system:payment", now);
            if (customer != null) {
                emailOutboxWriter.enqueue(customer.getEmail(), "Pagamento aprovado — pedido confirmado",
                        "Olá, %s! O pagamento do pedido %s foi aprovado e seu pedido está confirmado. Total: %s."
                                .formatted(customer.getName(), order.getId(), order.getTotalAmount()));
            }
            ordersConfirmed.increment();
            audit.record("system", "order-payment-result", "ORDER_CONFIRMED", "order", order.getId().toString(), null,
                    Map.of("paymentId", event.paymentId().toString()));
            LOG.infof("Pedido confirmado id=%s paymentId=%s", order.getId(), event.paymentId());
            return PaymentResultOutcome.CONFIRMED;
        }

        String reason = event.reason() == null || event.reason().isBlank() ? "Pagamento recusado" : event.reason();
        inventoryService.releaseReservations(order.getId(), "Pagamento recusado", now);
        order.reject(reason, "system:payment", now);
        if (customer != null) {
            emailOutboxWriter.enqueue(customer.getEmail(), "Pagamento recusado — pedido não confirmado",
                    "Olá, %s! O pagamento do pedido %s foi recusado e as reservas de estoque foram liberadas. Motivo: %s."
                            .formatted(customer.getName(), order.getId(), reason));
        }
        ordersRejected.increment();
        audit.record("system", "order-payment-result", "ORDER_REJECTED", "order", order.getId().toString(), null,
                Map.of("reason", reason, "paymentId", event.paymentId().toString()));
        LOG.infof("Pedido rejeitado por pagamento recusado id=%s paymentId=%s motivo=%s",
                order.getId(), event.paymentId(), reason);
        return PaymentResultOutcome.REJECTED;
    }
}
