package com.example.orders.product;

import com.example.orders.support.TestDataFixture;
import io.quarkus.redis.datasource.RedisDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Valida a expiração real da entrada no Redis. Este teste roda com um perfil
 * de configuração próprio ({@code app.cache.product-ttl=2s}) para não esperar
 * os 5 minutos do TTL padrão.
 */
@QuarkusTest
@TestProfile(ProductCacheExpiryTest.ShortTtlProfile.class)
@TestSecurity(user = "test-admin", roles = {"admin"})
class ProductCacheExpiryTest {

    public static class ShortTtlProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("app.cache.product-ttl", "2s");
        }
    }

    @Inject
    TestDataFixture fixture;

    @Inject
    RedisDataSource redis;

    @Test
    void entradaExpiraPeloTtlEDepoisLeituraVoltaAoPostgres() {
        String category = "cat-expira-" + UUID.randomUUID();
        String originalName = "Produto Expira " + UUID.randomUUID();
        String body = """
                {"name":"%s","category":"%s","price":15.00,"initialStock":1}
                """.formatted(originalName, category);

        String id = given().contentType(ContentType.JSON).body(body)
                .when().post("/api/products")
                .then().statusCode(201)
                .extract().path("id");
        UUID productId = UUID.fromString(id);
        String key = ProductCache.productKey(productId);

        // Miss inicial -> popula com TTL de 2s.
        given().when().get("/api/products/{id}", id)
                .then().statusCode(200).body("name", equalTo(originalName));
        assertTrue(redis.key().exists(key));
        long ttl = redis.key().ttl(key);
        assertTrue(ttl > 0 && ttl <= 2, "TTL deveria ser de no máximo 2s, mas foi " + ttl);

        // Altera o banco sem invalidar: enquanto a chave existir, a leitura vem do cache.
        fixture.renameProductDirectly(productId, "Nome novo depois do TTL");
        given().when().get("/api/products/{id}", id)
                .then().statusCode(200).body("name", equalTo(originalName));

        // Espera a expiração natural da chave no Redis.
        Awaitility.await("expiração da chave no Redis")
                .atMost(Duration.ofSeconds(8))
                .pollInterval(Duration.ofMillis(200))
                .until(() -> !redis.key().exists(key));
        assertFalse(redis.key().exists(key));

        // Após expirar, a leitura é cache miss, busca o valor atual no PostgreSQL e repopula.
        given().when().get("/api/products/{id}", id)
                .then().statusCode(200).body("name", equalTo("Nome novo depois do TTL"));
        assertTrue(redis.key().exists(key));
    }
}
