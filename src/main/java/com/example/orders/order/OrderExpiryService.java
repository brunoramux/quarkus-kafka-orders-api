package com.example.orders.order;

import com.example.orders.audit.AuditService;
import com.example.orders.customer.Customer;
import com.example.orders.customer.CustomerRepository;
import com.example.orders.inventory.InventoryService;
import com.example.orders.notification.EmailOutboxWriter;
import com.example.orders.outbox.OutboxWriter;
import com.example.orders.messaging.event.PaymentCancelRequestedEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Expira pedidos em PAYMENT_PENDING cujas reservas de estoque venceram:
 * libera as reservas, solicita o cancelamento do pagamento, marca o pedido como
 * EXPIRED e notifica o cliente.
 */
@ApplicationScoped
public class OrderExpiryService {

    private static final Logger LOG = Logger.getLogger(OrderExpiryService.class);

    private final InventoryService inventoryService;
    private final OrderRepository orders;
    private final OutboxWriter outboxWriter;
    private final CustomerRepository customers;
    private final EmailOutboxWriter emailOutboxWriter;
    private final AuditService audit;
    private final Clock clock;
    private final Counter ordersExpired;

    @Inject
    public OrderExpiryService(InventoryService inventoryService, OrderRepository orders, OutboxWriter outboxWriter,
                              CustomerRepository customers, EmailOutboxWriter emailOutboxWriter, AuditService audit,
                              Clock clock, MeterRegistry meterRegistry) {
        this.inventoryService = inventoryService;
        this.orders = orders;
        this.outboxWriter = outboxWriter;
        this.customers = customers;
        this.emailOutboxWriter = emailOutboxWriter;
        this.audit = audit;
        this.clock = clock;
        this.ordersExpired = meterRegistry.counter("orders.expired");
    }

    @Transactional
    public int expireOverdue(int limit) {
        Instant now = clock.instant();
        List<UUID> orderIds = inventoryService.findExpiredActiveReservationOrderIds(now, limit);
        int expired = 0;
        for (UUID orderId : orderIds) {
            Order order = orders.findByIdForUpdate(orderId).orElse(null);
            if (order == null || order.getStatus() != OrderStatus.PAYMENT_PENDING) {
                continue;
            }
            String reason = "Prazo de pagamento expirado";
            inventoryService.releaseReservations(orderId, "Reserva expirada", now);
            order.expire(reason, "system:expiry", now);

            UUID eventId = UUID.randomUUID();
            outboxWriter.enqueue(eventId, "Payment", orderId.toString(), PaymentCancelRequestedEvent.EVENT_TYPE,
                    PaymentCancelRequestedEvent.create(eventId, orderId, reason, now), now);

            Customer customer = customers.findById(order.getCustomerId());
            if (customer != null) {
                emailOutboxWriter.enqueue(customer.getEmail(), "Pedido expirado",
                        "Olá, %s! O prazo de pagamento do pedido %s expirou e as reservas de estoque foram liberadas."
                                .formatted(customer.getName(), orderId));
            }
            ordersExpired.increment();
            audit.record("system", "order-expiry", "ORDER_EXPIRED", "order", orderId.toString(), null,
                    Map.of("reason", reason));
            LOG.infof("Pedido expirado id=%s", orderId);
            expired++;
        }
        return expired;
    }
}
