package com.example.orders.inventory;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;

import java.util.UUID;

@ApplicationScoped
public class InventoryRepository implements PanacheRepositoryBase<InventoryItem, UUID> {

    /**
     * Carrega a linha de estoque com {@code SELECT ... FOR UPDATE}.
     * Deve ser chamado dentro de uma transação ativa; o lock é mantido até o
     * commit/rollback.
     */
    public InventoryItem lockByProductId(UUID productId) {
        return getEntityManager().find(InventoryItem.class, productId, LockModeType.PESSIMISTIC_WRITE);
    }
}
