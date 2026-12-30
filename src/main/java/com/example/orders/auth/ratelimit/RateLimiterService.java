package com.example.orders.auth.ratelimit;

import com.example.orders.auth.SecureTokens;
import com.example.orders.common.error.TooManyRequestsException;
import io.quarkus.redis.datasource.RedisDataSource;
import io.quarkus.redis.datasource.keys.KeyCommands;
import io.quarkus.redis.datasource.value.ValueCommands;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;

/**
 * Rate limit simples por janela fixa no Redis (INCR + EXPIRE na primeira
 * ocorrência). O identificador é armazenado como hash para não colocar e-mails
 * em claro nas chaves. Em caso de indisponibilidade do Redis, falha aberto
 * (registra aviso) para não bloquear login/recuperação.
 */
@ApplicationScoped
public class RateLimiterService {

    private static final Logger LOG = Logger.getLogger(RateLimiterService.class);
    private static final String PREFIX = "ratelimit:";

    private final ValueCommands<String, String> values;
    private final KeyCommands<String> keys;
    private final Clock clock;

    @Inject
    public RateLimiterService(RedisDataSource redis, Clock clock) {
        this.values = redis.value(String.class);
        this.keys = redis.key(String.class);
        this.clock = clock;
    }

    public void check(String scope, String identifier, int limit, Duration window) {
        if (limit <= 0) {
            return;
        }
        String key = PREFIX + scope + ":" + SecureTokens.sha256Hex(identifier);
        try {
            long count = values.incr(key);
            if (count == 1) {
                keys.expire(key, window);
            }
            if (count > limit) {
                throw new TooManyRequestsException("RATE_LIMIT_EXCEEDED",
                        "Muitas tentativas. Aguarde alguns minutos e tente novamente.");
            }
        } catch (TooManyRequestsException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.warnf("Redis indisponível no rate limit scope=%s; permitindo requisição (%s)", scope, e.getMessage());
        }
    }
}
