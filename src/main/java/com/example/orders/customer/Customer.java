package com.example.orders.customer;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Perfil de negócio do cliente, vinculado a uma identidade externa:
 * (auth_provider, auth_subject). Para OIDC: provider="oidc" e subject="sub" do token.
 * Para autenticação própria: provider="own" e subject=id do usuário local.
 */
@Entity
@Table(name = "customers")
public class Customer extends PanacheEntityBase {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "auth_provider", nullable = false, length = 20)
    private String authProvider;

    @Column(name = "auth_subject", nullable = false, length = 255)
    private String authSubject;

    @Column(name = "email", nullable = false, length = 320)
    private String email;

    @Column(name = "name", length = 160)
    private String name;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Customer() {
    }

    public static Customer create(UUID id, String authProvider, String authSubject, String email, String name, Instant now) {
        Customer customer = new Customer();
        customer.id = id;
        customer.authProvider = authProvider;
        customer.authSubject = authSubject;
        customer.email = email;
        customer.name = name;
        customer.createdAt = now;
        customer.updatedAt = now;
        return customer;
    }

    public void updateProfile(String email, String name, Instant now) {
        this.email = email;
        this.name = name;
        this.updatedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public String getAuthProvider() {
        return authProvider;
    }

    public String getAuthSubject() {
        return authSubject;
    }

    public String getEmail() {
        return email;
    }

    public String getName() {
        return name;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
