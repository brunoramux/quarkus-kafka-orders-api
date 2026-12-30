package com.example.orders.product;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

/**
 * Produto do catálogo. O estoque NÃO fica nesta entidade: ele vive na tabela
 * {@code inventory} e é gerenciado pelo módulo {@code inventory}.
 */
@Entity
@Table(name = "products")
public class Product extends PanacheEntityBase {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "name", nullable = false, length = 160)
    private String name;

    @Column(name = "description", columnDefinition = "text")
    private String description;

    @Column(name = "category", nullable = false, length = 80)
    private String category;

    @Column(name = "price", nullable = false, precision = 12, scale = 2)
    private BigDecimal price;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Product() {
        // exigido pelo JPA
    }

    public static Product create(UUID id, String name, String description, String category, BigDecimal price, Instant now) {
        Product product = new Product();
        product.id = id;
        product.name = name;
        product.description = description;
        product.category = category;
        product.price = normalizeMoney(price);
        product.active = true;
        product.createdAt = now;
        product.updatedAt = now;
        return product;
    }

    public void updateDetails(String name, String description, String category, BigDecimal price, Instant now) {
        this.name = name;
        this.description = description;
        this.category = category;
        this.price = normalizeMoney(price);
        this.updatedAt = now;
    }

    /** Desativação é soft delete e idempotente: apenas marca {@code active = false}. */
    public void deactivate(Instant now) {
        if (this.active) {
            this.active = false;
            this.updatedAt = now;
        }
    }

    private static BigDecimal normalizeMoney(BigDecimal value) {
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }

    public UUID getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public String getCategory() {
        return category;
    }

    public BigDecimal getPrice() {
        return price;
    }

    public boolean isActive() {
        return active;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
