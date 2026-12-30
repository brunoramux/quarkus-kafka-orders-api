package com.example.orders.product;

import com.example.orders.common.http.PageRequest;
import com.example.orders.support.TestDataFixture;
import io.quarkus.redis.datasource.RedisDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestSecurity(user = "test-admin", roles = {"admin"})
class ProductApiTest {

    @Inject
    TestDataFixture fixture;

    @Inject
    RedisDataSource redis;

    @Inject
    ProductCache productCache;

    @Test
    void criarConsultarCacheHitAtualizarDesativarEInvalidar() {
        String category = "cat-" + UUID.randomUUID();
        String originalName = "Teclado " + UUID.randomUUID();

        String createBody = """
                {"name":"%s","description":"Teclado mecânico","category":"%s","price":199.90,"initialStock":10}
                """.formatted(originalName, category);

        io.restassured.response.Response created = given().contentType(ContentType.JSON).body(createBody)
                .when().post("/api/products")
                .then()
                .statusCode(201)
                .body("name", equalTo(originalName))
                .body("category", equalTo(category))
                .body("price", equalTo(199.90f))
                .body("active", equalTo(true))
                .body("createdAt", notNullValue())
                .body("updatedAt", notNullValue())
                .body("$", not(hasKey("initialStock")))
                .body("$", not(hasKey("quantity")))
                .extract().response();
        String id = created.path("id");
        assertNotNull(id);
        assertTrue(created.getHeader("Location").endsWith("/api/products/" + id));
        UUID productId = UUID.fromString(id);
        String productKey = ProductCache.productKey(productId);

        // Logo após o POST o produto ainda não está em cache (a escrita só invalida a listagem).
        assertFalse(redis.key().exists(productKey));

        // 1) Cache miss: busca no PostgreSQL e popula o Redis com TTL.
        given().when().get("/api/products/{id}", id)
                .then().statusCode(200).body("name", equalTo(originalName));
        assertTrue(redis.key().exists(productKey));
        long ttl = redis.key().ttl(productKey);
        assertTrue(ttl > 0 && ttl <= 300, "TTL esperado entre 1s e 5min, mas foi " + ttl);

        // 2) Cache hit: alterar o banco por fora (sem invalidar) e ainda assim receber o valor antigo.
        fixture.renameProductDirectly(productId, "Nome alterado direto no banco");
        given().when().get("/api/products/{id}", id)
                .then().statusCode(200).body("name", equalTo(originalName));

        // 3) Invalidação no update: a chave é removida e a próxima leitura traz o novo valor.
        String updateBody = """
                {"name":"Teclado Mecânico v2","description":"Switch azul","category":"%s","price":249.90}
                """.formatted(category);
        given().contentType(ContentType.JSON).body(updateBody)
                .when().put("/api/products/{id}", id)
                .then().statusCode(200)
                .body("name", equalTo("Teclado Mecânico v2"))
                .body("price", equalTo(249.90f));
        assertFalse(redis.key().exists(productKey), "A chave do produto deve ser removida no update");

        given().when().get("/api/products/{id}", id)
                .then().statusCode(200)
                .body("name", equalTo("Teclado Mecânico v2"))
                .body("price", equalTo(249.90f));
        assertTrue(redis.key().exists(productKey));

        // 4) Estoque é recurso separado, sempre lido do PostgreSQL, e não muda no update do produto.
        given().when().get("/api/products/{id}/stock", id)
                .then().statusCode(200).body("quantity", equalTo(10));
        given().contentType(ContentType.JSON).body("{\"quantity\":7}")
                .when().put("/api/products/{id}/stock", id)
                .then().statusCode(200).body("quantity", equalTo(7)).body("productId", equalTo(id));
        given().when().get("/api/products/{id}/stock", id)
                .then().statusCode(200).body("quantity", equalTo(7));

        // 5) Listagem: popula o cache de lista (chave versionada).
        ProductCatalogQuery query = new ProductCatalogQuery(PageRequest.of(0, 20), category, true);
        String listKey = productCache.listKey(query);
        given().queryParam("category", category).queryParam("active", true)
                .when().get("/api/products")
                .then().statusCode(200)
                .body("totalElements", equalTo(1))
                .body("content[0].id", equalTo(id));
        assertTrue(redis.key().exists(listKey), "A página do catálogo deve estar em cache");

        // 6) Desativação: remove a chave do produto e invalida as listagens; o estoque permanece.
        given().when().delete("/api/products/{id}", id).then().statusCode(204);
        assertFalse(redis.key().exists(productKey), "A chave do produto deve ser removida na desativação");

        given().queryParam("category", category).queryParam("active", true)
                .when().get("/api/products")
                .then().statusCode(200)
                .body("totalElements", equalTo(0))
                .body("content", empty());

        given().queryParam("category", category).queryParam("active", false)
                .when().get("/api/products")
                .then().statusCode(200)
                .body("totalElements", equalTo(1))
                .body("content[0].id", equalTo(id))
                .body("content[0].active", equalTo(false));

        given().when().get("/api/products/{id}", id)
                .then().statusCode(200).body("active", equalTo(false));
        given().when().get("/api/products/{id}/stock", id)
                .then().statusCode(200).body("quantity", equalTo(7));

        // Desativar de novo é idempotente.
        given().when().delete("/api/products/{id}", id).then().statusCode(204);
    }

    @Test
    void paginacaoFiltrosEOrdenacaoDeterministica() {
        String category = "cat-" + UUID.randomUUID();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String nameA = "A-Produto-" + suffix;
        String nameB = "B-Produto-" + suffix;
        String nameC = "C-Produto-" + suffix;

        createProduct(nameC, category, "30.00", 1);
        String idA = createProduct(nameA, category, "10.00", 2);
        String idB = createProduct(nameB, category, "20.00", 3);

        // Página 0, tamanho 2: ordenação por nome asc.
        given().queryParam("category", category).queryParam("page", 0).queryParam("size", 2)
                .when().get("/api/products")
                .then().statusCode(200)
                .body("page", equalTo(0))
                .body("size", equalTo(2))
                .body("totalElements", equalTo(3))
                .body("totalPages", equalTo(2))
                .body("first", equalTo(true))
                .body("last", equalTo(false))
                .body("content", hasSize(2))
                .body("content.name", contains(nameA, nameB));

        // Página 1, tamanho 2: último item.
        given().queryParam("category", category).queryParam("page", 1).queryParam("size", 2)
                .when().get("/api/products")
                .then().statusCode(200)
                .body("totalElements", equalTo(3))
                .body("totalPages", equalTo(2))
                .body("first", equalTo(false))
                .body("last", equalTo(true))
                .body("content", hasSize(1))
                .body("content[0].name", equalTo(nameC));

        // Página além do fim: conteúdo vazio, totais preservados.
        given().queryParam("category", category).queryParam("page", 5).queryParam("size", 2)
                .when().get("/api/products")
                .then().statusCode(200)
                .body("content", empty())
                .body("totalElements", equalTo(3))
                .body("totalPages", equalTo(2))
                .body("first", equalTo(false))
                .body("last", equalTo(true));

        // Filtro de categoria é case-insensitive e normalizado (mesma chave de cache).
        given().queryParam("category", category.toUpperCase()).queryParam("size", 100)
                .when().get("/api/products")
                .then().statusCode(200)
                .body("totalElements", equalTo(3))
                .body("content.name", contains(nameA, nameB, nameC));

        // Filtro por situação após desativar B.
        given().when().delete("/api/products/{id}", idB).then().statusCode(204);

        List<String> ativos = given().queryParam("category", category).queryParam("active", true).queryParam("size", 100)
                .when().get("/api/products")
                .then().statusCode(200)
                .body("totalElements", equalTo(2))
                .extract().path("content.id");
        assertEquals(2, ativos.size(), "Devem restar 2 produtos ativos na categoria");
        assertTrue(ativos.contains(idA));
        assertFalse(ativos.contains(idB), "Produto desativado não deve aparecer em active=true");

        given().queryParam("category", category).queryParam("active", false).queryParam("size", 100)
                .when().get("/api/products")
                .then().statusCode(200)
                .body("totalElements", equalTo(1))
                .body("content.id", contains(idB));
    }

    @Test
    void validacaoDeEntradaEErrosPadronizados() {
        // Campos inválidos em lote -> 400 com todos os detalhes.
        given().contentType(ContentType.JSON)
                .body("""
                        {"name":"","description":"x","category":"","price":-1.00,"initialStock":-5}
                        """)
                .when().post("/api/products")
                .then().statusCode(400)
                .body("code", equalTo("VALIDATION_ERROR"))
                .body("status", equalTo(400))
                .body("message", notNullValue())
                .body("path", equalTo("/api/products"))
                .body("requestId", notNullValue())
                .body("details.field", hasItems("name", "category", "price", "initialStock"));

        // Campos obrigatórios ausentes e escala monetária inválida.
        given().contentType(ContentType.JSON)
                .body("""
                        {"name":"Sem estoque inicial","category":"cat","price":10.999}
                        """)
                .when().post("/api/products")
                .then().statusCode(400)
                .body("code", equalTo("VALIDATION_ERROR"))
                .body("details.field", hasItems("price", "initialStock"));

        // JSON malformado.
        given().contentType(ContentType.JSON).body("{\"name\": ")
                .when().post("/api/products")
                .then().statusCode(400)
                .body("code", equalTo("MALFORMED_REQUEST"));

        // Paginação e filtros inválidos.
        given().queryParam("page", -1).when().get("/api/products")
                .then().statusCode(400).body("code", equalTo("INVALID_PAGE"));
        given().queryParam("size", 101).when().get("/api/products")
                .then().statusCode(400).body("code", equalTo("INVALID_PAGE_SIZE"));
        given().queryParam("active", "talvez").when().get("/api/products")
                .then().statusCode(400).body("code", equalTo("INVALID_PARAMETER"));
        given().queryParam("page", "abc").when().get("/api/products")
                .then().statusCode(400).body("code", equalTo("INVALID_PARAMETER"));

        // Recursos inexistentes.
        UUID inexistente = UUID.randomUUID();
        given().when().get("/api/products/{id}", inexistente)
                .then().statusCode(404).body("code", equalTo("PRODUCT_NOT_FOUND"));
        given().contentType(ContentType.JSON)
                .body("{\"name\":\"X\",\"category\":\"Y\",\"price\":1.00}")
                .when().put("/api/products/{id}", inexistente)
                .then().statusCode(404).body("code", equalTo("PRODUCT_NOT_FOUND"));
        given().when().delete("/api/products/{id}", inexistente)
                .then().statusCode(404).body("code", equalTo("PRODUCT_NOT_FOUND"));
        given().when().get("/api/products/{id}/stock", inexistente)
                .then().statusCode(404).body("code", equalTo("PRODUCT_NOT_FOUND"));
        given().contentType(ContentType.JSON).body("{\"quantity\":5}")
                .when().put("/api/products/{id}/stock", inexistente)
                .then().statusCode(404).body("code", equalTo("PRODUCT_NOT_FOUND"));

        // Estoque inválido.
        given().contentType(ContentType.JSON).body("{\"quantity\":-1}")
                .when().put("/api/products/{id}/stock", inexistente)
                .then().statusCode(400)
                .body("code", equalTo("VALIDATION_ERROR"))
                .body("details.field", hasItems("quantity"));

        // Rota inexistente.
        given().when().get("/api/rota-que-nao-existe")
                .then().statusCode(404).body("code", equalTo("NOT_FOUND"));
    }

    private String createProduct(String name, String category, String price, int stock) {
        String body = """
                {"name":"%s","description":"Produto de teste","category":"%s","price":%s,"initialStock":%d}
                """.formatted(name, category, price, stock);
        return given().contentType(ContentType.JSON).body(body)
                .when().post("/api/products")
                .then().statusCode(201)
                .extract().path("id");
    }
}
