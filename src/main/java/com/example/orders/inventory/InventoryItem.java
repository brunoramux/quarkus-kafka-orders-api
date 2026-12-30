package com.example.orders.inventory;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Saldo de estoque de um produto:
 * quantity = saldo físico (on hand); reservedQuantity = parte reservada para
 * pedidos aguardando pagamento; available = quantity - reservedQuantity.
 */
@Entity
@Table(name = "inventory")
public class InventoryItem extends PanacheEntityBase {

    @Id
    @Column(name = "product_id", nullable = false, updatable = false)
    private UUID productId;

    @Column(name = "quantity", nullable = false)
    private int quantity;

    @Column(name = "reserved_quantity", nullable = false)
    private int reservedQuantity;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected InventoryItem() {
        // exigido pelo JPA
    }

    public static InventoryItem withQuantity(UUID productId, int quantity, Instant now) {
        if (quantity < 0) {
            throw new IllegalArgumentException("A quantidade em estoque não pode ser negativa");
        }
        InventoryItem item = new InventoryItem();
        item.productId = productId;
        item.quantity = quantity;
        item.reservedQuantity = 0;
        item.updatedAt = now;
        return item;
    }

    public int available() {
        return quantity - reservedQuantity;
    }

    /** Define o saldo físico; não pode ficar abaixo do que já está reservado. */
    public void setQuantity(int newQuantity, Instant now) {
        if (newQuantity < 0) {
            throw new IllegalArgumentException("A quantidade em estoque não pode ser negativa");
        }
        if (newQuantity < reservedQuantity) {
            throw new IllegalArgumentException(
                    "Saldo físico (" + newQuantity + ") não pode ser menor que o reservado (" + reservedQuantity + ")");
        }
        this.quantity = newQuantity;
        this.updatedAt = now;
    }

    /** Reserva parte do saldo disponível (não altera o saldo físico). */
    public void reserve(int amount, Instant now) {
        if (amount <= 0) {
            throw new IllegalArgumentException("A quantidade a reservar deve ser positiva");
        }
        if (amount > available()) {
            throw new IllegalStateException("Tentativa de reservar " + amount + " com disponível " + available());
        }
        this.reservedQuantity += amount;
        this.updatedAt = now;
    }

    /** Consome uma reserva: o saldo físico e o reservado diminuem juntos. */
    public void consumeReserved(int amount, Instant now) {
        if (amount <= 0) {
            throw new IllegalArgumentException("A quantidade a consumir deve ser positiva");
        }
        if (amount > reservedQuantity || amount > quantity) {
            throw new IllegalStateException("Reserva insuficiente para consumir " + amount);
        }
        this.quantity -= amount;
        this.reservedQuantity -= amount;
        this.updatedAt = now;
    }

    /** Libera uma reserva sem alterar o saldo físico. */
    public void releaseReserved(int amount, Instant now) {
        if (amount <= 0) {
            throw new IllegalArgumentException("A quantidade a liberar deve ser positiva");
        }
        if (amount > reservedQuantity) {
            throw new IllegalStateException("Reserva insuficiente para liberar " + amount);
        }
        this.reservedQuantity -= amount;
        this.updatedAt = now;
    }

    public UUID getProductId() {
        return productId;
    }

    public int getQuantity() {
        return quantity;
    }

    public int getReservedQuantity() {
        return reservedQuantity;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
