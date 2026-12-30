package com.example.orders.order;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;
import jakarta.persistence.TypedQuery;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class OrderRepository implements PanacheRepositoryBase<Order, UUID> {

    /** Carrega o pedido e seus itens em uma única consulta (leitura). */
    public Optional<Order> findByIdWithItems(UUID id) {
        List<Order> result = getEntityManager()
                .createQuery("select distinct o from PurchaseOrder o left join fetch o.items where o.id = :id", Order.class)
                .setParameter("id", id)
                .getResultList();
        return result.stream().findFirst();
    }

    /**
     * Carrega o pedido com lock pessimista de linha (SELECT ... FOR UPDATE).
     * Usado por todas as transições de estado para serializar concorrência
     * (cancelamento x pagamento x expiração x consumo de evento).
     */
    public Optional<Order> findByIdForUpdate(UUID id) {
        return Optional.ofNullable(getEntityManager().find(Order.class, id, LockModeType.PESSIMISTIC_WRITE));
    }

    /** Listagem paginada (offset) com filtros opcionais e ordenação determinística. */
    public List<Order> findPage(OrderStatus status, UUID customerId, int page, int size) {
        TypedQuery<Order> query = getEntityManager().createQuery(
                "select o from PurchaseOrder o" + where(status, customerId, false)
                        + " order by o.createdAt desc, o.id desc", Order.class);
        bind(query, status, customerId, null);
        query.setFirstResult(page * size);
        query.setMaxResults(size);
        return query.getResultList();
    }

    public long count(OrderStatus status, UUID customerId) {
        TypedQuery<Long> query = getEntityManager().createQuery(
                "select count(o) from PurchaseOrder o" + where(status, customerId, false), Long.class);
        bind(query, status, customerId, null);
        return query.getSingleResult();
    }

    /**
     * Paginação por cursor (keyset) em (createdAt desc, id desc): busca até
     * {@code limit} pedidos estritamente anteriores ao cursor informado.
     */
    public List<Order> findFeed(OrderStatus status, UUID customerId, Instant cursorCreatedAt, UUID cursorId, int limit) {
        boolean hasCursor = cursorCreatedAt != null && cursorId != null;
        TypedQuery<Order> query = getEntityManager().createQuery(
                "select o from PurchaseOrder o" + where(status, customerId, hasCursor)
                        + " order by o.createdAt desc, o.id desc", Order.class);
        bind(query, status, customerId, hasCursor ? new Cursor(cursorCreatedAt, cursorId) : null);
        query.setMaxResults(limit);
        return query.getResultList();
    }

    private static String where(OrderStatus status, UUID customerId, boolean hasCursor) {
        StringBuilder where = new StringBuilder(" where 1 = 1");
        if (status != null) {
            where.append(" and o.status = :status");
        }
        if (customerId != null) {
            where.append(" and o.customerId = :customerId");
        }
        if (hasCursor) {
            where.append(" and (o.createdAt < :cursorCreatedAt or (o.createdAt = :cursorCreatedAt and o.id < :cursorId))");
        }
        return where.toString();
    }

    private static void bind(TypedQuery<?> query, OrderStatus status, UUID customerId, Cursor cursor) {
        if (status != null) {
            query.setParameter("status", status);
        }
        if (customerId != null) {
            query.setParameter("customerId", customerId);
        }
        if (cursor != null) {
            query.setParameter("cursorCreatedAt", cursor.createdAt());
            query.setParameter("cursorId", cursor.id());
        }
    }

    private record Cursor(Instant createdAt, UUID id) {
    }
}
