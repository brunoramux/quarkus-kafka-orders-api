package com.example.orders.auth;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class AuthUserRepository implements PanacheRepositoryBase<AuthUser, UUID> {

    public Optional<AuthUser> findByEmailNormalized(String emailNormalized) {
        return find("emailNormalized", emailNormalized).firstResultOptional();
    }
}
