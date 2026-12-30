package com.example.orders.inventory;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class StockReservationRepository implements PanacheRepositoryBase<StockReservation, UUID> {

    public List<StockReservation> findActiveByOrderId(UUID orderId) {
        return list("orderId = ?1 and status = ?2 order by productId", orderId, ReservationStatus.ACTIVE);
    }

    public List<StockReservation> findByOrderId(UUID orderId) {
        return list("orderId = ?1 order by productId", orderId);
    }

    public List<StockReservation> findExpiredActive(Instant now, int limit) {
        return find("status = ?1 and expiresAt <= ?2 order by expiresAt", ReservationStatus.ACTIVE, now)
                .page(0, limit)
                .list();
    }
}
