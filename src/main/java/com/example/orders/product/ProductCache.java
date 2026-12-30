package com.example.orders.product;

import com.example.orders.common.config.CacheConfig;
import com.example.orders.common.http.PageResponse;
import com.example.orders.product.dto.ProductResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.redis.datasource.RedisDataSource;
import io.quarkus.redis.datasource.keys.KeyCommands;
import io.quarkus.redis.datasource.value.SetArgs;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.redis.datasource.value.ValueCommands;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Cache-aside do catálogo no Redis.
 *
 * <p>Chaves:
 * <ul>
 *   <li>{@code orders:catalog:product:{id}} -> JSON de {@link ProductResponse};</li>
 *   <li>{@code orders:catalog:list:v{versao}:p{pagina}:s{tamanho}:{hash}} ->
 *       JSON de uma página do catálogo. A versão vem de
 *       {@code orders:catalog:version}, incrementada a cada escrita; assim
 *       todas as páginas antigas são invalidadas de uma vez, sem usar
 *       {@code KEYS}/{@code SCAN}.</li>
 * </ul>
 *
 * <p>O Redis é tratado como acelerador opcional: qualquer falha de conexão ou
 * JSON inválido é registrada em log e a leitura segue para o PostgreSQL.
 */
@ApplicationScoped
public class ProductCache {

    public static final String PRODUCT_KEY_PREFIX = "orders:catalog:product:";
    public static final String VERSION_KEY = "orders:catalog:version";
    public static final String LIST_KEY_PREFIX = "orders:catalog:list:";

    private static final Logger LOG = Logger.getLogger(ProductCache.class);

    private final ValueCommands<String, String> values;
    private final KeyCommands<String> keys;
    private final ObjectMapper objectMapper;
    private final JavaType listPageType;
    private final Duration ttl;
    private final Counter hitCounter;
    private final Counter missCounter;

    @Inject
    public ProductCache(RedisDataSource redis, ObjectMapper objectMapper, CacheConfig cacheConfig,
                        MeterRegistry meterRegistry) {
        this.values = redis.value(String.class);
        this.keys = redis.key(String.class);
        this.objectMapper = objectMapper;
        this.ttl = cacheConfig.productTtl();
        this.listPageType = objectMapper.getTypeFactory().constructParametricType(PageResponse.class, ProductResponse.class);
        this.hitCounter = meterRegistry.counter("cache.requests", "cache", "catalog", "result", "hit");
        this.missCounter = meterRegistry.counter("cache.requests", "cache", "catalog", "result", "miss");
    }

    // ------------------------------------------------------------------
    // Produto individual
    // ------------------------------------------------------------------

    public Optional<ProductResponse> getProduct(UUID id) {
        String key = productKey(id);
        try {
            String json = values.get(key);
            if (json == null) {
                missCounter.increment();
                LOG.debugf("Cache MISS produto chave=%s", key);
                return Optional.empty();
            }
            LOG.debugf("Cache HIT produto chave=%s", key);
            hitCounter.increment();
            return Optional.of(objectMapper.readValue(json, ProductResponse.class));
        } catch (JsonProcessingException e) {
            LOG.warnf("Entrada inválida no cache do produto chave=%s; removendo", key);
            safeDelete(key);
            missCounter.increment();
            return Optional.empty();
        } catch (RuntimeException e) {
            LOG.warnf("Redis indisponível ao ler produto chave=%s; usando PostgreSQL (%s)", key, e.getMessage());
            missCounter.increment();
            return Optional.empty();
        }
    }

    public void putProduct(ProductResponse product) {
        String key = productKey(product.id());
        try {
            values.set(key, objectMapper.writeValueAsString(product), new SetArgs().ex(ttl));
            LOG.debugf("Cache SET produto chave=%s ttl=%s", key, ttl);
        } catch (JsonProcessingException e) {
            LOG.warnf("Não foi possível serializar produto chave=%s para o cache", key);
        } catch (RuntimeException e) {
            LOG.warnf("Redis indisponível ao gravar produto chave=%s (%s)", key, e.getMessage());
        }
    }

    /** Remove a entrada do produto (usado em update/desativação). */
    public void evictProduct(UUID id) {
        safeDelete(productKey(id));
    }

    // ------------------------------------------------------------------
    // Listagem paginada do catálogo
    // ------------------------------------------------------------------

    public Optional<PageResponse<ProductResponse>> getList(ProductCatalogQuery query) {
        String key = null;
        try {
            key = listKey(query);
            String json = values.get(key);
            if (json == null) {
                missCounter.increment();
                LOG.debugf("Cache MISS lista chave=%s", key);
                return Optional.empty();
            }
            LOG.debugf("Cache HIT lista chave=%s", key);
            hitCounter.increment();
            PageResponse<ProductResponse> page = objectMapper.readValue(json, listPageType);
            return Optional.of(page);
        } catch (JsonProcessingException e) {
            LOG.warnf("Entrada inválida no cache de lista chave=%s; removendo", key);
            if (key != null) {
                safeDelete(key);
            }
            missCounter.increment();
            return Optional.empty();
        } catch (RuntimeException e) {
            LOG.warnf("Redis indisponível ao ler lista do catálogo; usando PostgreSQL (%s)", e.getMessage());
            missCounter.increment();
            return Optional.empty();
        }
    }

    public void putList(ProductCatalogQuery query, PageResponse<ProductResponse> page) {
        try {
            String key = listKey(query);
            values.set(key, objectMapper.writeValueAsString(page), new SetArgs().ex(ttl));
            LOG.debugf("Cache SET lista chave=%s ttl=%s", key, ttl);
        } catch (JsonProcessingException e) {
            LOG.warnf("Não foi possível serializar lista do catálogo para o cache");
        } catch (RuntimeException e) {
            LOG.warnf("Redis indisponível ao gravar lista do catálogo (%s)", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Invalidação e chaves
    // ------------------------------------------------------------------

    /**
     * Invalida todas as listagens de forma lógica: incrementa a versão do
     * catálogo. As entradas antigas deixam de ser consultadas e expiram pelo TTL.
     */
    public void invalidateCatalog() {
        try {
            values.incr(VERSION_KEY);
        } catch (RuntimeException e) {
            LOG.warnf("Redis indisponível ao incrementar versão do catálogo (%s)", e.getMessage());
        }
    }

    public static String productKey(UUID id) {
        return PRODUCT_KEY_PREFIX + id;
    }

    /** Chave da lista para a versão atual do catálogo (faz uma leitura no Redis). */
    public String listKey(ProductCatalogQuery query) {
        long version = currentVersion();
        String hash = sha256Hex(query.canonicalForm()).substring(0, 16);
        return LIST_KEY_PREFIX + "v" + version
                + ":p" + query.pageRequest().page()
                + ":s" + query.pageRequest().size()
                + ":" + hash;
    }

    private long currentVersion() {
        String raw = values.get(VERSION_KEY);
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private void safeDelete(String key) {
        try {
            keys.del(key);
        } catch (RuntimeException e) {
            LOG.warnf("Redis indisponível ao remover chave=%s (%s)", key, e.getMessage());
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível", e);
        }
    }
}
