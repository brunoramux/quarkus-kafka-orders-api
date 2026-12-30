package com.example.orders.order;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Pedido. O nome da entidade JPA é {@code PurchaseOrder} para não colidir com
 * a palavra-chave {@code ORDER} em JPQL/HQL; a tabela é {@code orders}.
 */
@Entity(name = "PurchaseOrder")
@Table(name = "orders")
public class Order extends PanacheEntityBase {

    private static final int REASON_MAX_LENGTH = 255;

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "customer_id", nullable = false, updatable = false)
    private UUID customerId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private OrderStatus status;

    @Column(name = "region", nullable = false, length = 60)
    private String region;

    @Column(name = "total_amount", nullable = false, precision = 14, scale = 2)
    private BigDecimal totalAmount;

    @Column(name = "rejection_reason", length = 255)
    private String rejectionReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    private List<OrderItem> items = new ArrayList<>();

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    private List<OrderStatusHistory> history = new ArrayList<>();

    protected Order() {
        // exigido pelo JPA
    }

    /**
     * Cria um pedido em {@link OrderStatus#PENDING} registrando a transição inicial.
     * O total é sempre calculado das linhas; nunca vem do cliente.
     */
    public static Order place(UUID id, UUID customerId, String region, List<OrderLine> lines,
                              String changedBy, Instant now) {
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("Um pedido precisa de pelo menos um item");
        }
        Order order = new Order();
        order.id = id;
        order.customerId = customerId;
        order.region = region;
        order.createdAt = now;
        order.updatedAt = now;
        order.status = OrderStatus.PENDING;

        BigDecimal total = BigDecimal.ZERO.setScale(2, RoundingMode.UNNECESSARY);
        for (OrderLine line : lines) {
            OrderItem item = new OrderItem(order, line.productId(), line.unitPrice(), line.quantity());
            order.items.add(item);
            total = total.add(item.getLineTotal());
        }
        order.totalAmount = total;
        order.history.add(new OrderStatusHistory(order, null, OrderStatus.PENDING, null, changedBy, now));
        return order;
    }

    /** PENDING -> PAYMENT_PENDING (estoque reservado, pagamento solicitado). */
    public void beginPayment(String changedBy, Instant now) {
        transition(Set.of(OrderStatus.PENDING), OrderStatus.PAYMENT_PENDING, null, changedBy, now);
    }

    /** PAYMENT_PENDING -> CONFIRMED (pagamento aprovado e reserva consumida). */
    public void confirm(String changedBy, Instant now) {
        transition(Set.of(OrderStatus.PAYMENT_PENDING), OrderStatus.CONFIRMED, null, changedBy, now);
        this.confirmedAt = now;
    }

    /** PENDING ou PAYMENT_PENDING -> REJECTED. */
    public void reject(String reason, String changedBy, Instant now) {
        String safeReason = normalizeReason(reason, "Estoque insuficiente");
        transition(Set.of(OrderStatus.PENDING, OrderStatus.PAYMENT_PENDING), OrderStatus.REJECTED,
                safeReason, changedBy, now);
        this.rejectionReason = safeReason;
    }

    /** PENDING ou PAYMENT_PENDING -> CANCELLED. */
    public void cancel(String reason, String changedBy, Instant now) {
        transition(Set.of(OrderStatus.PENDING, OrderStatus.PAYMENT_PENDING), OrderStatus.CANCELLED,
                normalizeReason(reason, "Cancelado"), changedBy, now);
    }

    /** PAYMENT_PENDING -> EXPIRED (prazo de pagamento/reserva vencido). */
    public void expire(String reason, String changedBy, Instant now) {
        transition(Set.of(OrderStatus.PAYMENT_PENDING), OrderStatus.EXPIRED,
                normalizeReason(reason, "Prazo de pagamento expirado"), changedBy, now);
    }

    private void transition(Set<OrderStatus> allowedFrom, OrderStatus target, String reason,
                            String changedBy, Instant now) {
        if (!allowedFrom.contains(this.status)) {
            throw new IllegalStateException("Transição inválida de " + this.status + " para " + target
                    + " no pedido " + id);
        }
        OrderStatus previous = this.status;
        this.status = target;
        this.updatedAt = now;
        this.history.add(new OrderStatusHistory(this, previous, target, reason, changedBy, now));
    }

    private static String normalizeReason(String reason, String fallback) {
        String value = reason == null || reason.isBlank() ? fallback : reason.trim();
        return value.length() <= REASON_MAX_LENGTH ? value : value.substring(0, REASON_MAX_LENGTH);
    }

    public UUID getId() {
        return id;
    }

    public UUID getCustomerId() {
        return customerId;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public String getRegion() {
        return region;
    }

    public BigDecimal getTotalAmount() {
        return totalAmount;
    }

    public String getRejectionReason() {
        return rejectionReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getConfirmedAt() {
        return confirmedAt;
    }

    public List<OrderItem> getItems() {
        return Collections.unmodifiableList(items);
    }

    public List<OrderStatusHistory> getHistory() {
        return Collections.unmodifiableList(history);
    }
}
