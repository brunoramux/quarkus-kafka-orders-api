package com.example.orders.order;

import com.example.orders.audit.AuditService;
import com.example.orders.customer.Customer;
import com.example.orders.customer.CustomerRepository;
import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.ReservationResult;
import com.example.orders.messaging.ProcessedEventRepository;
import com.example.orders.notification.EmailOutboxWriter;
import com.example.orders.order.event.OrderCreatedEvent;
import com.example.orders.outbox.OutboxWriter;
import com.example.orders.messaging.event.PaymentRequestedEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Processa {@code order.created} de forma idempotente.
 *
 * <p>Em UMA transação PostgreSQL:
 * <ol>
 *   <li>registra o evento em {@code processed_events} (duplicatas são ignoradas);</li>
 *   <li>bloqueia a linha do pedido ({@code FOR UPDATE}) e verifica que está PENDING;</li>
 *   <li>tenta reservar o estoque de todos os itens (lock ordenado, tudo ou nada);</li>
 *   <li>se reservar: pedido vira PAYMENT_PENDING e um evento {@code payment.requested}
 *       é gravado no Outbox da mesma transação;</li>
 *   <li>se faltar estoque: pedido vira REJECTED, nenhuma reserva é criada e um
 *       e-mail de recusa é enfileirado em {@code email_outbox}.</li>
 * </ol>
 */
@ApplicationScoped
public class OrderSettlementService {

    public static final String CONSUMER_NAME = "order-settlement";

    private static final Logger LOG = Logger.getLogger(OrderSettlementService.class);

    private final OrderRepository orders;
    private final InventoryService inventoryService;
    private final ProcessedEventRepository processedEvents;
    private final CustomerRepository customers;
    private final EmailOutboxWriter emailOutboxWriter;
    private final OutboxWriter outboxWriter;
    private final AuditService audit;
    private final Clock clock;
    private final Duration reservationTtl;
    private final Counter ordersRejected;

    @Inject
    public OrderSettlementService(OrderRepository orders,
                                  InventoryService inventoryService,
                                  ProcessedEventRepository processedEvents,
                                  CustomerRepository customers,
                                  EmailOutboxWriter emailOutboxWriter,
                                  OutboxWriter outboxWriter,
                                  AuditService audit,
                                  Clock clock,
                                  MeterRegistry meterRegistry,
                                  @ConfigProperty(name = "app.payment.reservation-ttl") Duration reservationTtl) {
        this.orders = orders;
        this.inventoryService = inventoryService;
        this.processedEvents = processedEvents;
        this.customers = customers;
        this.emailOutboxWriter = emailOutboxWriter;
        this.outboxWriter = outboxWriter;
        this.audit = audit;
        this.clock = clock;
        this.reservationTtl = reservationTtl;
        this.ordersRejected = meterRegistry.counter("orders.rejected", "reason", "stock");
    }

    @Transactional
    public SettlementOutcome handle(OrderCreatedEvent event) {
        Instant now = clock.instant();

        if (!processedEvents.tryMarkProcessed(event.eventId(), CONSUMER_NAME, now)) {
            LOG.infof("Evento duplicado ignorado eventId=%s pedidoId=%s", event.eventId(), event.orderId());
            return SettlementOutcome.DUPLICATE;
        }

        Order order = orders.findByIdForUpdate(event.orderId())
                .orElseThrow(() -> new IllegalStateException("Pedido não encontrado para o evento: " + event.orderId()));
        if (order.getStatus() != OrderStatus.PENDING) {
            LOG.infof("Evento eventId=%s sem efeito: pedido id=%s já está %s",
                    event.eventId(), order.getId(), order.getStatus());
            return SettlementOutcome.ALREADY_SETTLED;
        }

        Map<UUID, Integer> requested = new TreeMap<>();
        for (OrderItem item : order.getItems()) {
            requested.merge(item.getProductId(), item.getQuantity(), Integer::sum);
        }
        Customer customer = customers.findById(order.getCustomerId());

        ReservationResult reservation = inventoryService.tryReserve(
                order.getId(), requested, now.plus(reservationTtl), now);
        if (!reservation.reserved()) {
            String reason = "Estoque insuficiente para o produto %s (solicitado %d, disponível %d)"
                    .formatted(reservation.failedProductId(), reservation.requestedQuantity(), reservation.availableQuantity());
            order.reject(reason, "system:settlement", now);
            if (customer != null) {
                emailOutboxWriter.enqueue(customer.getEmail(), "Pedido recusado",
                        "Olá, %s! Seu pedido %s foi recusado: %s."
                                .formatted(customer.getName(), order.getId(), reason));
            }
            ordersRejected.increment();
            audit.record("system", "order-settlement", "ORDER_REJECTED", "order", order.getId().toString(), null,
                    Map.of("reason", reason));
            LOG.infof("Pedido rejeitado por falta de estoque id=%s eventId=%s motivo=%s",
                    order.getId(), event.eventId(), reason);
            return SettlementOutcome.REJECTED;
        }

        order.beginPayment("system:settlement", now);
        UUID paymentEventId = UUID.randomUUID();
        PaymentRequestedEvent paymentEvent = PaymentRequestedEvent.create(
                paymentEventId, order.getId(), order.getCustomerId(),
                customer == null ? null : customer.getEmail(), order.getTotalAmount(), now);
        outboxWriter.enqueue(paymentEventId, "Payment", order.getId().toString(),
                PaymentRequestedEvent.EVENT_TYPE, paymentEvent, now);
        if (customer != null) {
            emailOutboxWriter.enqueue(customer.getEmail(), "Pedido recebido",
                    "Olá, %s! Recebemos seu pedido %s no valor de %s. Aguardando confirmação do pagamento."
                            .formatted(customer.getName(), order.getId(), order.getTotalAmount()));
        }
        audit.record("system", "order-settlement", "ORDER_PAYMENT_PENDING", "order", order.getId().toString(), null,
                Map.of("totalAmount", order.getTotalAmount().toPlainString()));
        LOG.infof("Pedido aguardando pagamento id=%s eventId=%s", order.getId(), event.eventId());
        return SettlementOutcome.PAYMENT_PENDING;
    }
}
