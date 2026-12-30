package com.example.orders.order;

import com.example.orders.common.error.ConflictException;
import com.example.orders.order.dto.OrderResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Idempotência da criação de pedidos via cabeçalho {@code Idempotency-Key}.
 *
 * <p>Os métodos participam da MESMA transação da criação do pedido:
 * <ul>
 *   <li>{@code INSERT ... ON CONFLICT DO NOTHING} reserva a chave; se outra
 *       transação simultânea já tiver inserido, o PostgreSQL bloqueia até o
 *       commit/rollback dela;</li>
 *   <li>se a chave já existia, compara o hash do corpo: corpo diferente → 409;
 *       mesmo corpo com resposta gravada → devolve a resposta original;</li>
 *   <li>se a transação original falhar, a chave também sofre rollback e a
 *       requisição pode ser repetida com segurança.</li>
 * </ul>
 */
@ApplicationScoped
public class IdempotencyService {

    private final EntityManager entityManager;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Duration ttl;

    @Inject
    public IdempotencyService(EntityManager entityManager, ObjectMapper objectMapper, Clock clock,
                              @ConfigProperty(name = "app.idempotency.ttl", defaultValue = "24h") Duration ttl) {
        this.entityManager = entityManager;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.ttl = ttl;
    }

    public record BeginResult(boolean replay, OrderResponse response) {
    }

    /** Retorna replay=true com a resposta original, ou replay=false quando a chave foi reservada agora. */
    public BeginResult beginOrReplay(UUID customerId, String key, String requestHash) {
        Instant now = clock.instant();
        entityManager.createNativeQuery("""
                        DELETE FROM idempotency_keys
                        WHERE customer_id = :customerId AND idempotency_key = :key AND expires_at <= :now
                        """)
                .setParameter("customerId", customerId)
                .setParameter("key", key)
                .setParameter("now", now)
                .executeUpdate();

        int inserted = entityManager.createNativeQuery("""
                        INSERT INTO idempotency_keys (customer_id, idempotency_key, request_hash, created_at, expires_at)
                        VALUES (:customerId, :key, :hash, :now, :expiresAt)
                        ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                        """)
                .setParameter("customerId", customerId)
                .setParameter("key", key)
                .setParameter("hash", requestHash)
                .setParameter("now", now)
                .setParameter("expiresAt", now.plus(ttl))
                .executeUpdate();
        if (inserted == 1) {
            return new BeginResult(false, null);
        }

        Object[] existing = (Object[]) entityManager.createNativeQuery("""
                        SELECT request_hash, response_body::text
                        FROM idempotency_keys
                        WHERE customer_id = :customerId AND idempotency_key = :key
                        """)
                .setParameter("customerId", customerId)
                .setParameter("key", key)
                .getSingleResult();
        String storedHash = (String) existing[0];
        if (!storedHash.equals(requestHash)) {
            throw new ConflictException("IDEMPOTENCY_KEY_REUSED",
                    "A Idempotency-Key informada já foi utilizada com um corpo de requisição diferente.");
        }
        String responseJson = (String) existing[1];
        if (responseJson == null) {
            throw new ConflictException("IDEMPOTENCY_IN_PROGRESS",
                    "Já existe uma requisição em andamento com esta Idempotency-Key.");
        }
        try {
            return new BeginResult(true, objectMapper.readValue(responseJson, OrderResponse.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Resposta idempotente armazenada é inválida", e);
        }
    }

    /** Grava a resposta para replays futuros (mesma transação da criação). */
    public void complete(UUID customerId, String key, int status, OrderResponse response) {
        String json;
        try {
            json = objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Falha ao serializar resposta idempotente", e);
        }
        entityManager.createNativeQuery("""
                        UPDATE idempotency_keys
                        SET response_status = :status, response_body = CAST(:body AS jsonb)
                        WHERE customer_id = :customerId AND idempotency_key = :key
                        """)
                .setParameter("status", status)
                .setParameter("body", json)
                .setParameter("customerId", customerId)
                .setParameter("key", key)
                .executeUpdate();
    }
}
