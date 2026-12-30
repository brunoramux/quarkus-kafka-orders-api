package com.example.orders.order;

import com.example.orders.audit.AuditService;
import com.example.orders.common.error.ConflictException;
import com.example.orders.common.error.InvalidRequestException;
import com.example.orders.common.error.NotFoundException;
import com.example.orders.common.error.UnprocessableEntityException;
import com.example.orders.common.http.PageRequest;
import com.example.orders.common.http.PageResponse;
import com.example.orders.customer.CurrentCustomerService;
import com.example.orders.customer.Customer;
import com.example.orders.inventory.InventoryService;
import com.example.orders.notification.EmailOutboxWriter;
import com.example.orders.order.dto.CreateOrderRequest;
import com.example.orders.order.dto.OrderCreationResult;
import com.example.orders.order.dto.OrderFeedResponse;
import com.example.orders.order.dto.OrderHistoryResponse;
import com.example.orders.order.dto.OrderItemRequest;
import com.example.orders.order.dto.OrderResponse;
import com.example.orders.order.dto.OrderSummaryResponse;
import com.example.orders.order.event.OrderCreatedEvent;
import com.example.orders.outbox.OutboxWriter;
import com.example.orders.messaging.event.PaymentCancelRequestedEvent;
import com.example.orders.product.ProductService;
import com.example.orders.product.ProductSnapshot;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Casos de uso de pedidos: criação (com Outbox transacional e Idempotency-Key),
 * consulta com controle de acesso por cliente, listagem offset/cursor, histórico
 * e cancelamento.
 */
@ApplicationScoped
public class OrderService {

    private static final Logger LOG = Logger.getLogger(OrderService.class);
    private static final int IDEMPOTENCY_KEY_MAX_LENGTH = 100;

    private final OrderRepository orders;
    private final OrderStatusHistoryRepository history;
    private final ProductService productService;
    private final InventoryService inventoryService;
    private final OutboxWriter outboxWriter;
    private final CurrentCustomerService currentCustomerService;
    private final IdempotencyService idempotencyService;
    private final EmailOutboxWriter emailOutboxWriter;
    private final AuditService audit;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Counter ordersCreated;

    @Inject
    public OrderService(OrderRepository orders,
                        OrderStatusHistoryRepository history,
                        ProductService productService,
                        InventoryService inventoryService,
                        OutboxWriter outboxWriter,
                        CurrentCustomerService currentCustomerService,
                        IdempotencyService idempotencyService,
                        EmailOutboxWriter emailOutboxWriter,
                        AuditService audit,
                        ObjectMapper objectMapper,
                        Clock clock,
                        MeterRegistry meterRegistry) {
        this.orders = orders;
        this.history = history;
        this.productService = productService;
        this.inventoryService = inventoryService;
        this.outboxWriter = outboxWriter;
        this.currentCustomerService = currentCustomerService;
        this.idempotencyService = idempotencyService;
        this.emailOutboxWriter = emailOutboxWriter;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.ordersCreated = meterRegistry.counter("orders.created");
    }

    @Transactional
    public OrderCreationResult create(CreateOrderRequest request, String rawIdempotencyKey) {
        Customer customer = currentCustomerService.requireCurrent();
        Instant now = clock.instant();
        String idempotencyKey = normalizeIdempotencyKey(rawIdempotencyKey);

        if (idempotencyKey != null) {
            String requestHash = sha256(request);
            IdempotencyService.BeginResult begin = idempotencyService.beginOrReplay(customer.getId(), idempotencyKey, requestHash);
            if (begin.replay()) {
                return new OrderCreationResult(begin.response(), true);
            }
        }

        // 1. Validação estrutural: produtos repetidos são rejeitados.
        Set<UUID> productIds = new LinkedHashSet<>();
        Map<UUID, Integer> quantityByProduct = new LinkedHashMap<>();
        for (OrderItemRequest item : request.items()) {
            if (!productIds.add(item.productId())) {
                throw new InvalidRequestException("DUPLICATE_PRODUCT_ITEM",
                        "O pedido contém mais de um item para o produto " + item.productId() + ".");
            }
            quantityByProduct.put(item.productId(), item.quantity());
        }

        // 2. Produtos existentes/ativos e preço vigente (snapshot).
        Map<UUID, ProductSnapshot> products = productService.findSnapshots(productIds);
        List<OrderLine> lines = new ArrayList<>(request.items().size());
        for (OrderItemRequest item : request.items()) {
            ProductSnapshot product = products.get(item.productId());
            if (product == null) {
                throw new NotFoundException("PRODUCT_NOT_FOUND", "Produto não encontrado: " + item.productId());
            }
            if (!product.active()) {
                throw new UnprocessableEntityException("PRODUCT_INACTIVE",
                        "Produto inativo não pode ser vendido: " + item.productId());
            }
            lines.add(new OrderLine(product.id(), product.price(), item.quantity()));
        }

        // 3. Pré-checagem sem lock (feedback rápido). A reserva autoritativa ocorre no consumidor.
        inventoryService.assertAvailable(quantityByProduct);

        // 4. Pedido + itens + histórico inicial (PENDING).
        UUID orderId = UUID.randomUUID();
        String actor = "customer:" + customer.getId();
        Order order = Order.place(orderId, customer.getId(), request.region().trim(), lines, actor, now);
        orders.persist(order);

        // 5. Evento na tabela Outbox, na mesma transação.
        UUID eventId = UUID.randomUUID();
        OrderCreatedEvent event = OrderMapper.toCreatedEvent(eventId, order, now);
        outboxWriter.enqueue(eventId, OrderCreatedEvent.AGGREGATE_TYPE, orderId.toString(),
                OrderCreatedEvent.EVENT_TYPE, event, now);

        OrderResponse response = OrderMapper.toResponse(order);
        if (idempotencyKey != null) {
            idempotencyService.complete(customer.getId(), idempotencyKey, 201, response);
        }
        ordersCreated.increment();
        audit.record("customer", customer.getId().toString(), "ORDER_CREATED", "order", orderId.toString(), null,
                Map.of("totalAmount", order.getTotalAmount().toPlainString(), "items", order.getItems().size()));
        LOG.infof("Pedido criado id=%s cliente=%s status=%s itens=%d total=%s outboxEventId=%s",
                orderId, customer.getId(), order.getStatus(), order.getItems().size(), order.getTotalAmount(), eventId);
        return new OrderCreationResult(response, false);
    }

    @Transactional
    public OrderResponse findById(UUID id) {
        Order order = orders.findByIdWithItems(id).orElseThrow(() -> orderNotFound(id));
        authorizeRead(order);
        return OrderMapper.toResponse(order);
    }

    @Transactional
    public List<OrderHistoryResponse> history(UUID id) {
        Order order = orders.findById(id);
        if (order == null) {
            throw orderNotFound(id);
        }
        authorizeRead(order);
        return history.listByOrderId(id).stream().map(OrderMapper::toHistory).toList();
    }

    @Transactional
    public PageResponse<OrderSummaryResponse> list(OrderStatus status, PageRequest pageRequest) {
        UUID customerFilter = customerFilter();
        List<OrderSummaryResponse> content = orders.findPage(status, customerFilter, pageRequest.page(), pageRequest.size())
                .stream().map(OrderMapper::toSummary).toList();
        long total = orders.count(status, customerFilter);
        return PageResponse.of(content, pageRequest.page(), pageRequest.size(), total);
    }

    /** Listagem por cursor (keyset), estável mesmo com novos pedidos chegando. */
    @Transactional
    public OrderFeedResponse feed(OrderStatus status, String rawCursor, int limit) {
        if (limit < 1 || limit > PageRequest.MAX_SIZE) {
            throw new InvalidRequestException("INVALID_LIMIT", "O parâmetro 'limit' deve estar entre 1 e 100.");
        }
        UUID customerFilter = customerFilter();
        Instant cursorCreatedAt = null;
        UUID cursorId = null;
        if (rawCursor != null && !rawCursor.isBlank()) {
            try {
                String decoded = new String(Base64.getUrlDecoder().decode(rawCursor), StandardCharsets.UTF_8);
                int separator = decoded.lastIndexOf('|');
                cursorCreatedAt = Instant.parse(decoded.substring(0, separator));
                cursorId = UUID.fromString(decoded.substring(separator + 1));
            } catch (RuntimeException e) {
                throw new InvalidRequestException("INVALID_CURSOR", "Cursor inválido.");
            }
        }
        List<Order> rows = orders.findFeed(status, customerFilter, cursorCreatedAt, cursorId, limit + 1);
        boolean hasNext = rows.size() > limit;
        List<Order> page = hasNext ? rows.subList(0, limit) : rows;
        List<OrderSummaryResponse> content = page.stream().map(OrderMapper::toSummary).toList();
        String nextCursor = null;
        if (hasNext && !page.isEmpty()) {
            Order last = page.get(page.size() - 1);
            String raw = last.getCreatedAt() + "|" + last.getId();
            nextCursor = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }
        return new OrderFeedResponse(content, nextCursor, hasNext);
    }

    /**
     * Cancela um pedido em PENDING ou PAYMENT_PENDING. Em PAYMENT_PENDING libera
     * as reservas de estoque e solicita o cancelamento do pagamento. Bloqueia a
     * linha do pedido para serializar com pagamento/expiração.
     */
    @Transactional
    public OrderResponse cancel(UUID id, String reason) {
        Order order = orders.findByIdForUpdate(id).orElseThrow(() -> orderNotFound(id));
        Customer current = currentCustomerService.requireCurrent();
        boolean staff = currentCustomerService.isStaff();
        if (!staff && !order.getCustomerId().equals(current.getId())) {
            throw orderNotFound(id);
        }
        if (order.getStatus() != OrderStatus.PENDING && order.getStatus() != OrderStatus.PAYMENT_PENDING) {
            throw new ConflictException("ORDER_NOT_CANCELLABLE",
                    "Pedido em status " + order.getStatus() + " não pode ser cancelado.");
        }
        Instant now = clock.instant();
        String actor = staff ? "staff:" + current.getId() : "customer:" + current.getId();
        boolean hadReservation = order.getStatus() == OrderStatus.PAYMENT_PENDING;
        if (hadReservation) {
            inventoryService.releaseReservations(order.getId(), "Pedido cancelado", now);
        }
        String safeReason = reason == null || reason.isBlank() ? "Cancelado pelo cliente" : reason.trim();
        order.cancel(safeReason, actor, now);

        if (hadReservation) {
            UUID eventId = UUID.randomUUID();
            PaymentCancelRequestedEvent event = PaymentCancelRequestedEvent.create(eventId, order.getId(), safeReason, now);
            outboxWriter.enqueue(eventId, "Payment", order.getId().toString(), PaymentCancelRequestedEvent.EVENT_TYPE, event, now);
        }
        Customer customer = currentCustomerService.findById(order.getCustomerId());
        emailOutboxWriter.enqueue(customer.getEmail(), "Pedido cancelado",
                "Olá, %s! Seu pedido %s foi cancelado. Motivo: %s.".formatted(customer.getName(), order.getId(), safeReason));
        audit.record(actor.startsWith("staff") ? "staff" : "customer", current.getId().toString(), "ORDER_CANCELLED",
                "order", order.getId().toString(), null, Map.of("reason", safeReason));
        LOG.infof("Pedido cancelado id=%s por=%s", order.getId(), actor);
        return OrderMapper.toResponse(order);
    }

    // ------------------------------------------------------------------

    private void authorizeRead(Order order) {
        if (currentCustomerService.isStaff()) {
            return;
        }
        Customer current = currentCustomerService.requireCurrent();
        if (!order.getCustomerId().equals(current.getId())) {
            // 404 (e não 403) para não revelar a existência de pedidos de outros clientes.
            throw orderNotFound(order.getId());
        }
    }

    private UUID customerFilter() {
        return currentCustomerService.isStaff() ? null : currentCustomerService.requireCurrent().getId();
    }

    private String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String key = raw.trim();
        if (key.length() > IDEMPOTENCY_KEY_MAX_LENGTH) {
            throw new InvalidRequestException("INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key deve ter no máximo " + IDEMPOTENCY_KEY_MAX_LENGTH + " caracteres.");
        }
        return key;
    }

    private String sha256(CreateOrderRequest request) {
        try {
            byte[] json = objectMapper.writeValueAsBytes(request);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Falha ao calcular hash da requisição idempotente", e);
        }
    }

    private static NotFoundException orderNotFound(UUID id) {
        return new NotFoundException("ORDER_NOT_FOUND", "Pedido não encontrado: " + id);
    }
}
