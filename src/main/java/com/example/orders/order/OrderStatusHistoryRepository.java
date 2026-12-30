package com.example.orders.order;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class OrderStatusHistoryRepository implements PanacheRepositoryBase<OrderStatusHistory, Long> {

    public List<OrderStatusHistory> listByOrderId(UUID orderId) {
        return list("order.id = ?1 order by id asc", orderId);
    }
}
