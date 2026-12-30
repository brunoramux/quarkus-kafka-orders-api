package com.example.orders.inventory;

import com.example.orders.common.error.ConflictException;
import com.example.orders.common.error.NotFoundException;
import com.example.orders.inventory.dto.StockMovementResponse;
import com.example.orders.inventory.dto.StockResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Estoque com ledger e reservas.
 *
 * <p>O saldo tem duas dimensões: {@code quantity} (físico) e
 * {@code reservedQuantity}. A reserva aumenta o reservado sem baixar o físico;
 * o consumo (pagamento aprovado) baixa os dois; a liberação (rejeição,
 * cancelamento, expiração) só diminui o reservado. Toda alteração gera um
 * lançamento em {@code stock_movements}.
 *
 * <p>Operações que mudam saldo bloqueiam as linhas de estoque em ordem crescente
 * de {@code product_id} (evita deadlocks). Métodos transacionais participam da
 * transação do chamador (REQUIRED).
 */
@ApplicationScoped
public class InventoryService {

    private final InventoryRepository inventory;
    private final StockReservationRepository reservations;
    private final StockMovementRepository movements;
    private final Clock clock;

    @Inject
    public InventoryService(InventoryRepository inventory, StockReservationRepository reservations,
                            StockMovementRepository movements, Clock clock) {
        this.inventory = inventory;
        this.reservations = reservations;
        this.movements = movements;
        this.clock = clock;
    }

    /** Cria a linha de estoque inicial (chamado na criação do produto) e registra a entrada. */
    @Transactional
    public void createStock(UUID productId, int initialQuantity, Instant now) {
        inventory.persist(InventoryItem.withQuantity(productId, initialQuantity, now));
        if (initialQuantity > 0) {
            movements.persist(StockMovement.of(productId, MovementType.RESTOCK, initialQuantity, null,
                    "Estoque inicial", now));
        }
    }

    public StockResponse getStock(UUID productId) {
        InventoryItem item = inventory.findById(productId);
        if (item == null) {
            throw productNotFound(productId);
        }
        return toResponse(item);
    }

    @Transactional
    public StockResponse setStock(UUID productId, int quantity) {
        InventoryItem item = inventory.lockByProductId(productId);
        if (item == null) {
            throw productNotFound(productId);
        }
        int delta = quantity - item.getQuantity();
        if (delta == 0) {
            return toResponse(item);
        }
        if (quantity < item.getReservedQuantity()) {
            throw new ConflictException("STOCK_BELOW_RESERVED",
                    "O saldo físico não pode ficar abaixo do reservado (" + item.getReservedQuantity() + ").");
        }
        Instant now = clock.instant();
        item.setQuantity(quantity, now);
        movements.persist(StockMovement.of(productId, delta > 0 ? MovementType.RESTOCK : MovementType.ADJUST,
                Math.abs(delta), null, "Ajuste manual de estoque", now));
        return toResponse(item);
    }

    /**
     * Pré-checagem sem lock (feedback rápido na criação do pedido). A reserva
     * autoritativa é feita por {@link #tryReserve}.
     */
    public void assertAvailable(Map<UUID, Integer> requestedByProduct) {
        for (Map.Entry<UUID, Integer> entry : new TreeMap<>(requestedByProduct).entrySet()) {
            InventoryItem item = inventory.findById(entry.getKey());
            if (item == null) {
                throw new IllegalStateException("Estoque não encontrado para o produto " + entry.getKey());
            }
            if (item.available() < entry.getValue()) {
                throw new InsufficientStockException(entry.getKey(), entry.getValue(), item.available());
            }
        }
    }

    /**
     * Reserva autoritativa: bloqueia todas as linhas em ordem, valida todos os
     * itens e só então reserva todos. Se algum item não tiver disponível,
     * nenhuma reserva é criada nem alterada.
     */
    @Transactional
    public ReservationResult tryReserve(UUID orderId, Map<UUID, Integer> requestedByProduct,
                                        Instant expiresAt, Instant now) {
        List<UUID> orderedIds = requestedByProduct.keySet().stream().sorted().toList();
        Map<UUID, InventoryItem> locked = new LinkedHashMap<>();
        for (UUID productId : orderedIds) {
            InventoryItem item = inventory.lockByProductId(productId);
            if (item == null) {
                throw new IllegalStateException("Estoque não encontrado para o produto " + productId);
            }
            locked.put(productId, item);
        }
        for (UUID productId : orderedIds) {
            int wanted = requestedByProduct.get(productId);
            int available = locked.get(productId).available();
            if (available < wanted) {
                return ReservationResult.insufficient(productId, wanted, available);
            }
        }
        for (UUID productId : orderedIds) {
            int quantity = requestedByProduct.get(productId);
            locked.get(productId).reserve(quantity, now);
            reservations.persist(StockReservation.active(orderId, productId, quantity, expiresAt, now));
            movements.persist(StockMovement.of(productId, MovementType.RESERVE, quantity, orderId,
                    "Reserva para pedido", now));
        }
        return ReservationResult.success();
    }

    /**
     * Consome as reservas ativas de um pedido (pagamento aprovado): baixa o
     * saldo físico e o reservado. Idempotência é responsabilidade do chamador
     * (transição de estado do pedido + processed_events).
     */
    @Transactional
    public void consumeReservations(UUID orderId, Instant now) {
        List<StockReservation> active = reservations.findActiveByOrderId(orderId);
        if (active.isEmpty()) {
            throw new IllegalStateException("Nenhuma reserva ativa para o pedido " + orderId);
        }
        for (StockReservation reservation : active) {
            InventoryItem item = inventory.lockByProductId(reservation.getProductId());
            if (item == null) {
                throw new IllegalStateException("Estoque não encontrado para o produto " + reservation.getProductId());
            }
            item.consumeReserved(reservation.getQuantity(), now);
            reservation.consume(now);
            movements.persist(StockMovement.of(reservation.getProductId(), MovementType.CONSUME,
                    reservation.getQuantity(), orderId, "Consumo de reserva (pedido confirmado)", now));
        }
    }

    /**
     * Libera as reservas ativas de um pedido (rejeição/cancelamento/expiração).
     *
     * @return quantidade de reservas liberadas (0 se o pedido não tinha reservas ativas)
     */
    @Transactional
    public int releaseReservations(UUID orderId, String reason, Instant now) {
        List<StockReservation> active = reservations.findActiveByOrderId(orderId);
        for (StockReservation reservation : active) {
            InventoryItem item = inventory.lockByProductId(reservation.getProductId());
            if (item == null) {
                throw new IllegalStateException("Estoque não encontrado para o produto " + reservation.getProductId());
            }
            item.releaseReserved(reservation.getQuantity(), now);
            reservation.release(now);
            String note = reason == null ? "Liberação de reserva" : truncate("Liberação: " + reason, 255);
            movements.persist(StockMovement.of(reservation.getProductId(), MovementType.RELEASE,
                    reservation.getQuantity(), orderId, note, now));
        }
        return active.size();
    }

    /** IDs de pedidos com reservas ativas já vencidas em {@code now} (para o job de expiração). */
    public List<UUID> findExpiredActiveReservationOrderIds(Instant now, int limit) {
        return reservations.findExpiredActive(now, limit).stream()
                .map(StockReservation::getOrderId)
                .distinct()
                .toList();
    }

    public List<StockMovementResponse> listMovements(UUID productId) {
        if (inventory.findById(productId) == null) {
            throw productNotFound(productId);
        }
        return movements.listByProductId(productId).stream()
                .map(m -> new StockMovementResponse(m.getId(), m.getProductId(), m.getMovementType(),
                        m.getQuantity(), m.getOrderId(), m.getNote(), m.getCreatedAt()))
                .toList();
    }

    private static NotFoundException productNotFound(UUID productId) {
        return new NotFoundException("PRODUCT_NOT_FOUND", "Produto não encontrado: " + productId);
    }

    private static StockResponse toResponse(InventoryItem item) {
        return new StockResponse(item.getProductId(), item.getQuantity(), item.getReservedQuantity(),
                item.available(), item.getUpdatedAt());
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
