package com.example.orders.customer;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class CustomerRepository implements PanacheRepositoryBase<Customer, UUID> {

    public Optional<Customer> findByAuthIdentity(String provider, String subject) {
        return find("authProvider = ?1 and authSubject = ?2", provider, subject).firstResultOptional();
    }
}
