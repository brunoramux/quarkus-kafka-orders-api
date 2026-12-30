package com.example.orders.payment;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;

import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class PaymentRepository implements PanacheRepositoryBase<Payment, UUID> {

    public Optional<Payment> findByOrderId(UUID orderId) {
        return find("orderId", orderId).firstResultOptional();
    }

    public Optional<Payment> findByIdForUpdate(UUID id) {
        return Optional.ofNullable(getEntityManager().find(Payment.class, id, LockModeType.PESSIMISTIC_WRITE));
    }
}
