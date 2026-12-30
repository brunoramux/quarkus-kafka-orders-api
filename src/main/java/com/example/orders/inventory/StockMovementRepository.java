package com.example.orders.inventory;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class StockMovementRepository implements PanacheRepositoryBase<StockMovement, Long> {

    public List<StockMovement> listByProductId(UUID productId) {
        return list("productId = ?1 order by id asc", productId);
    }

    public List<StockMovement> listByOrderId(UUID orderId) {
        return list("orderId = ?1 order by id asc", orderId);
    }
}
