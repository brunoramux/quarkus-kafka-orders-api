package com.example.orders.support;

import com.example.orders.order.OrderStatus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Apoio exclusivo de testes: prepara estados que não são alcançáveis pela API
 * (ex.: pedido PENDING cujo estoque muda antes da reserva), faz leituras
 * diretas no banco e simula relógio/expiração.
 */
@ApplicationScoped
public class TestDataFixture {

    public static final UUID FIXTURE_CUSTOMER_ID = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

    @Inject
    EntityManager entityManager;

    public record OutboxRow(String status, int attempts, Instant availableAt, Instant lockedUntil,
                            String lastError, Instant publishedAt, Instant createdAt, String eventType) {
    }

    public record ItemSeed(UUID productId, BigDecimal unitPrice, int quantity) {
    }

    /** Atualiza o nome do produto direto no PostgreSQL, sem passar pelo serviço nem invalidar o cache. */
    @Transactional
    public void renameProductDirectly(UUID productId, String newName) {
        entityManager.createNativeQuery("UPDATE products SET name = :name WHERE id = :id")
                .setParameter("name", newName)
                .setParameter("id", productId)
                .executeUpdate();
    }

    /** Garante o cliente usado pelos pedidos semeados. */
    @Transactional
    public UUID fixtureCustomerId() {
        entityManager.createNativeQuery("""
                        INSERT INTO customers (id, auth_provider, auth_subject, email, name, created_at, updated_at)
                        VALUES (:id, 'test', 'fixture-customer', 'fixture@orders.local', 'Cliente Fixture', now(), now())
                        ON CONFLICT (auth_provider, auth_subject) DO NOTHING
                        """)
                .setParameter("id", FIXTURE_CUSTOMER_ID)
                .executeUpdate();
        return (UUID) entityManager.createNativeQuery(
                        "SELECT id FROM customers WHERE auth_provider = 'test' AND auth_subject = 'fixture-customer'")
                .getSingleResult();
    }

    /** Insere um pedido CONFIRMED com um item, em um instante de confirmação controlado. */
    @Transactional
    public UUID seedConfirmedOrder(UUID productId, BigDecimal unitPrice, int quantity, String region, Instant confirmedAt) {
        return seedConfirmedOrderWithItems(List.of(new ItemSeed(productId, unitPrice, quantity)), region, confirmedAt);
    }

    /** Insere um pedido CONFIRMED com vários itens, em um instante de confirmação controlado. */
    @Transactional
    public UUID seedConfirmedOrderWithItems(List<ItemSeed> items, String region, Instant confirmedAt) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("Informe ao menos um item");
        }
        UUID customerId = fixtureCustomerId();
        UUID orderId = UUID.randomUUID();
        BigDecimal total = BigDecimal.ZERO;
        for (ItemSeed item : items) {
            total = total.add(lineTotal(item.unitPrice(), item.quantity()));
        }
        insertOrder(orderId, customerId, "CONFIRMED", region, total, null, confirmedAt, confirmedAt, confirmedAt);
        for (ItemSeed item : items) {
            insertOrderItem(orderId, item.productId(), item.unitPrice(), item.quantity(),
                    lineTotal(item.unitPrice(), item.quantity()));
        }
        return orderId;
    }

    /** Insere um pedido em estado não confirmado (não deve aparecer nos relatórios). */
    @Transactional
    public UUID seedNonConfirmedOrder(OrderStatus status, String region, BigDecimal total, Instant createdAt) {
        if (status == OrderStatus.CONFIRMED) {
            throw new IllegalArgumentException("Use seedConfirmedOrder para pedidos confirmados");
        }
        UUID customerId = fixtureCustomerId();
        UUID orderId = UUID.randomUUID();
        String reason = status == OrderStatus.REJECTED ? "Seed de teste" : null;
        insertOrder(orderId, customerId, status.name(), region, total.setScale(2, RoundingMode.HALF_UP), reason,
                createdAt, createdAt, null);
        return orderId;
    }

    /** Insere um pedido PENDING com um item, sem passar pela API (sem pré-checagem de estoque). */
    @Transactional
    public UUID seedPendingOrder(UUID productId, BigDecimal unitPrice, int quantity, String region) {
        return seedPendingOrderWithItems(List.of(new ItemSeed(productId, unitPrice, quantity)), region);
    }

    /** Insere um pedido PENDING com vários itens, sem passar pela API. */
    @Transactional
    public UUID seedPendingOrderWithItems(List<ItemSeed> items, String region) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("Informe ao menos um item");
        }
        UUID customerId = fixtureCustomerId();
        Instant now = Instant.now();
        UUID orderId = UUID.randomUUID();
        BigDecimal total = BigDecimal.ZERO;
        for (ItemSeed item : items) {
            total = total.add(lineTotal(item.unitPrice(), item.quantity()));
        }
        insertOrder(orderId, customerId, "PENDING", region, total, null, now, now, null);
        insertHistory(orderId, null, "PENDING", null, "fixture", now);
        for (ItemSeed item : items) {
            insertOrderItem(orderId, item.productId(), item.unitPrice(), item.quantity(),
                    lineTotal(item.unitPrice(), item.quantity()));
        }
        return orderId;
    }

    /** Insere uma linha no Outbox pronta para reivindicação a partir de {@code availableAt}. */
    @Transactional
    public UUID insertOutboxRow(String eventType, String aggregateId, String payload, Instant availableAt) {
        UUID id = UUID.randomUUID();
        entityManager.createNativeQuery("""
                        INSERT INTO outbox_events
                            (id, aggregate_type, aggregate_id, event_type, payload, status, attempts, available_at, created_at)
                        VALUES
                            (:id, 'Test', :aggregateId, :eventType, CAST(:payload AS jsonb), 'PENDING', 0, :availableAt, :availableAt)
                        """)
                .setParameter("id", id)
                .setParameter("aggregateId", aggregateId)
                .setParameter("eventType", eventType)
                .setParameter("payload", payload)
                .setParameter("availableAt", availableAt)
                .executeUpdate();
        return id;
    }

    @Transactional
    public OutboxRow outboxRow(UUID id) {
        Object[] row = (Object[]) entityManager.createNativeQuery("""
                        SELECT status, attempts, available_at, locked_until, last_error, published_at, created_at, event_type
                        FROM outbox_events
                        WHERE id = :id
                        """)
                .setParameter("id", id)
                .getSingleResult();
        return mapOutboxRow(row);
    }

    @Transactional
    public OutboxRow latestOutboxRowForAggregate(String aggregateId) {
        Object[] row = (Object[]) entityManager.createNativeQuery("""
                        SELECT status, attempts, available_at, locked_until, last_error, published_at, created_at, event_type
                        FROM outbox_events
                        WHERE aggregate_id = :aggregateId
                        ORDER BY created_at DESC, id DESC
                        LIMIT 1
                        """)
                .setParameter("aggregateId", aggregateId)
                .getSingleResult();
        return mapOutboxRow(row);
    }

    @Transactional
    public List<OutboxRow> outboxRowsForAggregate(String aggregateId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT status, attempts, available_at, locked_until, last_error, published_at, created_at, event_type
                        FROM outbox_events
                        WHERE aggregate_id = :aggregateId
                        ORDER BY created_at ASC, id ASC
                        """)
                .setParameter("aggregateId", aggregateId)
                .getResultList();
        return rows.stream().map(TestDataFixture::mapOutboxRow).toList();
    }

    @Transactional
    public long processedEventCount(UUID eventId) {
        return ((Number) entityManager.createNativeQuery(
                        "SELECT COUNT(*) FROM processed_events WHERE event_id = :eventId")
                .setParameter("eventId", eventId)
                .getSingleResult()).longValue();
    }

    @Transactional
    public long processedEventCountForAggregate(String aggregateId) {
        return ((Number) entityManager.createNativeQuery("""
                        SELECT COUNT(*)
                        FROM processed_events pe
                        JOIN outbox_events oe ON oe.id = pe.event_id
                        WHERE oe.aggregate_id = :aggregateId
                        """)
                .setParameter("aggregateId", aggregateId)
                .getSingleResult()).longValue();
    }

    @Transactional
    public String orderStatus(UUID orderId) {
        return (String) entityManager.createNativeQuery("SELECT status FROM orders WHERE id = :id")
                .setParameter("id", orderId)
                .getSingleResult();
    }

    @Transactional
    public Instant confirmedAt(UUID orderId) {
        Object value = entityManager.createNativeQuery("SELECT confirmed_at FROM orders WHERE id = :id")
                .setParameter("id", orderId)
                .getSingleResult();
        return asInstant(value);
    }

    @Transactional
    public long orderHistoryCount(UUID orderId) {
        return ((Number) entityManager.createNativeQuery(
                        "SELECT COUNT(*) FROM order_status_history WHERE order_id = :id")
                .setParameter("id", orderId)
                .getSingleResult()).longValue();
    }

    /** Marca as reservas ativas do pedido como expiradas (para testar o job de expiração). */
    @Transactional
    public int expireReservationsForOrder(UUID orderId, Instant expiresAt) {
        return entityManager.createNativeQuery("""
                        UPDATE stock_reservations SET expires_at = :expiresAt, updated_at = now()
                        WHERE order_id = :orderId AND status = 'ACTIVE'
                        """)
                .setParameter("expiresAt", expiresAt)
                .setParameter("orderId", orderId)
                .executeUpdate();
    }

    @Transactional
    public long emailCountTo(String toEmail) {
        return ((Number) entityManager.createNativeQuery(
                        "SELECT COUNT(*) FROM email_outbox WHERE to_email = :to")
                .setParameter("to", toEmail)
                .getSingleResult()).longValue();
    }

    @Transactional
    public long emailCountToWithSubject(String toEmail, String subject) {
        return ((Number) entityManager.createNativeQuery(
                        "SELECT COUNT(*) FROM email_outbox WHERE to_email = :to AND subject = :subject")
                .setParameter("to", toEmail)
                .setParameter("subject", subject)
                .getSingleResult()).longValue();
    }

    @Transactional
    public long auditCount(String action, String targetId) {
        String sql = targetId == null
                ? "SELECT COUNT(*) FROM audit_events WHERE action = :action"
                : "SELECT COUNT(*) FROM audit_events WHERE action = :action AND target_id = :targetId";
        var query = entityManager.createNativeQuery(sql).setParameter("action", action);
        if (targetId != null) {
            query.setParameter("targetId", targetId);
        }
        return ((Number) query.getSingleResult()).longValue();
    }

    @Transactional
    public String paymentStatus(UUID orderId) {
        List<?> result = entityManager.createNativeQuery(
                        "SELECT status FROM payments WHERE order_id = :orderId")
                .setParameter("orderId", orderId)
                .getResultList();
        return result.isEmpty() ? null : (String) result.get(0);
    }

    // ------------------------------------------------------------------

    private static OutboxRow mapOutboxRow(Object[] row) {
        return new OutboxRow(
                (String) row[0],
                ((Number) row[1]).intValue(),
                asInstant(row[2]),
                asInstant(row[3]),
                (String) row[4],
                asInstant(row[5]),
                asInstant(row[6]),
                (String) row[7]);
    }

    private void insertOrder(UUID id, UUID customerId, String status, String region, BigDecimal total,
                             String rejectionReason, Instant createdAt, Instant updatedAt, Instant confirmedAt) {
        entityManager.createNativeQuery("""
                        INSERT INTO orders
                            (id, customer_id, status, region, total_amount, rejection_reason, created_at, updated_at, confirmed_at)
                        VALUES
                            (:id, :customerId, :status, :region, :total, :reason, :createdAt, :updatedAt, :confirmedAt)
                        """)
                .setParameter("id", id)
                .setParameter("customerId", customerId)
                .setParameter("status", status)
                .setParameter("region", region)
                .setParameter("total", total)
                .setParameter("reason", rejectionReason)
                .setParameter("createdAt", createdAt)
                .setParameter("updatedAt", updatedAt)
                .setParameter("confirmedAt", confirmedAt)
                .executeUpdate();
    }

    private void insertOrderItem(UUID orderId, UUID productId, BigDecimal unitPrice, int quantity, BigDecimal lineTotal) {
        entityManager.createNativeQuery("""
                        INSERT INTO order_items (id, order_id, product_id, unit_price, quantity, line_total)
                        VALUES (:id, :orderId, :productId, :unitPrice, :quantity, :lineTotal)
                        """)
                .setParameter("id", UUID.randomUUID())
                .setParameter("orderId", orderId)
                .setParameter("productId", productId)
                .setParameter("unitPrice", unitPrice.setScale(2, RoundingMode.UNNECESSARY))
                .setParameter("quantity", quantity)
                .setParameter("lineTotal", lineTotal)
                .executeUpdate();
    }

    private void insertHistory(UUID orderId, OrderStatus from, String to, String reason, String changedBy, Instant at) {
        entityManager.createNativeQuery("""
                        INSERT INTO order_status_history (order_id, from_status, to_status, reason, changed_by, changed_at)
                        VALUES (:orderId, :from, :to, :reason, :changedBy, :at)
                        """)
                .setParameter("orderId", orderId)
                .setParameter("from", from == null ? null : from.name())
                .setParameter("to", to)
                .setParameter("reason", reason)
                .setParameter("changedBy", changedBy)
                .setParameter("at", at)
                .executeUpdate();
    }

    private static BigDecimal lineTotal(BigDecimal unitPrice, int quantity) {
        return unitPrice.multiply(BigDecimal.valueOf(quantity)).setScale(2, RoundingMode.HALF_UP);
    }

    private static Instant asInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        if (value instanceof ZonedDateTime zonedDateTime) {
            return zonedDateTime.toInstant();
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime.toInstant(ZoneOffset.UTC);
        }
        throw new IllegalStateException("Tipo temporal inesperado: " + value.getClass());
    }
}
