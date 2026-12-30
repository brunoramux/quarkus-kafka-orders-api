package com.example.orders.payment;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Cobrança de um pedido. No laboratório o provedor é "mock"; o contrato serve a um PSP real. */
@Entity
@Table(name = "payments")
public class Payment extends PanacheEntityBase {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "order_id", nullable = false, unique = true, updatable = false)
    private UUID orderId;

    @Column(name = "customer_id", nullable = false, updatable = false)
    private UUID customerId;

    @Column(name = "amount", nullable = false, precision = 14, scale = 2)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private PaymentStatus status;

    @Column(name = "provider", nullable = false, length = 30)
    private String provider;

    @Column(name = "gateway_transaction_id", length = 120)
    private String gatewayTransactionId;

    @Column(name = "failure_reason", length = 255)
    private String failureReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "processed_at")
    private Instant processedAt;

    protected Payment() {
    }

    public static Payment pending(UUID id, UUID orderId, UUID customerId, BigDecimal amount, String provider, Instant now) {
        Payment payment = new Payment();
        payment.id = id;
        payment.orderId = orderId;
        payment.customerId = customerId;
        payment.amount = amount;
        payment.status = PaymentStatus.PENDING;
        payment.provider = provider;
        payment.createdAt = now;
        payment.updatedAt = now;
        return payment;
    }

    /**
     * Aplica um resultado final. Retorna false se o pagamento já estava nesse
     * mesmo estado final (idempotente); lança IllegalStateException se já
     * estava em outro estado final (conflito de webhook).
     */
    public boolean applyResult(boolean approved, String transactionId, String reason, Instant now) {
        PaymentStatus target = approved ? PaymentStatus.APPROVED : PaymentStatus.DECLINED;
        if (status == target) {
            return false;
        }
        if (status != PaymentStatus.PENDING) {
            throw new IllegalStateException("Pagamento " + id + " já está em estado final " + status);
        }
        this.status = target;
        this.gatewayTransactionId = transactionId;
        this.failureReason = approved ? null : truncate(reason == null || reason.isBlank() ? "Pagamento recusado" : reason, 255);
        this.processedAt = now;
        this.updatedAt = now;
        return true;
    }

    public boolean cancel(Instant now) {
        if (status != PaymentStatus.PENDING) {
            return false;
        }
        this.status = PaymentStatus.CANCELLED;
        this.updatedAt = now;
        this.processedAt = now;
        return true;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public UUID getCustomerId() {
        return customerId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getProvider() {
        return provider;
    }

    public String getGatewayTransactionId() {
        return gatewayTransactionId;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }
}
