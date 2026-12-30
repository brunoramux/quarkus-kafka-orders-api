package com.example.orders.reporting;

import com.example.orders.order.OrderStatus;
import com.example.orders.support.TestDataFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testa os relatórios em SQL nativo contra PostgreSQL real.
 *
 * <p>Os pedidos são semeados em janelas de tempo fixas (ano de 2001 e abril de
 * 2001), isoladas dos pedidos criados por outros testes (ano corrente), então
 * os totais não dependem da ordem de execução nem de limpeza de tabelas.
 *
 * <p>Janela principal: [2001-03-01T00:00:00Z, 2001-03-04T00:00:00Z).
 * <ul>
 *   <li>P1 (03-01T00:00:00Z, início INCLUSIVO): A x2 (20,00) + C x1 (5,00) = 25,00 — SUL</li>
 *   <li>P2 (03-02T10:00:00Z): B x3 = 60,00 — NORTE</li>
 *   <li>P3 (03-02T23:59:59Z): A x1 (10,00) + B x1 (20,00) = 30,00 — SUL</li>
 *   <li>P4 (03-04T00:00:00Z, fim EXCLUSIVO): A x5 = 50,00 — NORTE (fora da janela)</li>
 *   <li>P5 (02-28T23:59:59Z, antes do início): C x1 = 5,00 — SUL (fora da janela)</li>
 *   <li>P6 PENDING criado em 03-02 (não conta); P7 REJECTED em 03-02 (não conta)</li>
 * </ul>
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestSecurity(user = "test-admin", roles = {"admin"})
class ReportingApiTest {

    private static final String FROM = "2001-03-01T00:00:00Z";
    private static final String TO = "2001-03-04T00:00:00Z";
    private static final String EMPTY_FROM = "2002-01-01T00:00:00Z";
    private static final String EMPTY_TO = "2002-02-01T00:00:00Z";

    @Inject
    TestDataFixture fixture;

    @Inject
    ObjectMapper objectMapper;

    private UUID productA;
    private UUID productB;
    private UUID productC;
    private String nameA;
    private String nameB;
    private String nameC;
    private boolean seeded;

    /**
     * Semeia uma única vez por classe, antes do primeiro teste. Não usamos
     * {@code @BeforeAll} porque ele roda antes de o Quarkus configurar a porta
     * HTTP de teste do RestAssured.
     */
    @BeforeEach
    void seedOnce() {
        if (seeded) {
            return;
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        nameA = "Relatório A " + suffix;
        nameB = "Relatório B " + suffix;
        nameC = "Relatório C " + suffix;
        productA = createProduct(nameA, "10.00");
        productB = createProduct(nameB, "20.00");
        productC = createProduct(nameC, "5.00");

        // Janela principal
        fixture.seedConfirmedOrderWithItems(List.of(
                new TestDataFixture.ItemSeed(productA, new BigDecimal("10.00"), 2),
                new TestDataFixture.ItemSeed(productC, new BigDecimal("5.00"), 1)),
                "SUL", Instant.parse("2001-03-01T00:00:00Z"));
        fixture.seedConfirmedOrder(productB, new BigDecimal("20.00"), 3, "NORTE",
                Instant.parse("2001-03-02T10:00:00Z"));
        fixture.seedConfirmedOrderWithItems(List.of(
                new TestDataFixture.ItemSeed(productA, new BigDecimal("10.00"), 1),
                new TestDataFixture.ItemSeed(productB, new BigDecimal("20.00"), 1)),
                "SUL", Instant.parse("2001-03-02T23:59:59Z"));

        // Limites do período: exatamente em "to" (excluído) e antes de "from".
        fixture.seedConfirmedOrder(productA, new BigDecimal("10.00"), 5, "NORTE",
                Instant.parse("2001-03-04T00:00:00Z"));
        fixture.seedConfirmedOrder(productC, new BigDecimal("5.00"), 1, "SUL",
                Instant.parse("2001-02-28T23:59:59Z"));

        // Pedidos não confirmados dentro da janela não podem entrar em nenhum relatório.
        fixture.seedNonConfirmedOrder(OrderStatus.PENDING, "SUL", new BigDecimal("999.00"),
                Instant.parse("2001-03-02T12:00:00Z"));
        fixture.seedNonConfirmedOrder(OrderStatus.REJECTED, "SUL", new BigDecimal("888.00"),
                Instant.parse("2001-03-02T12:00:00Z"));

        // Janela separada para testar desempate determinístico por product_id
        // quando dois produtos têm o mesmo faturamento (10,00 cada).
        fixture.seedConfirmedOrder(productA, new BigDecimal("10.00"), 1, "SUL",
                Instant.parse("2001-04-01T12:00:00Z"));
        fixture.seedConfirmedOrder(productB, new BigDecimal("10.00"), 1, "SUL",
                Instant.parse("2001-04-01T12:00:00Z"));
        seeded = true;
    }

    @Test
    void topProdutosComPaginacaoContagemEDesempateDeterministico() throws Exception {
        JsonNode page0 = getJson("/api/reports/top-products",
                "from", FROM, "to", TO, "page", "0", "size", "2");

        assertEquals(3, page0.get("totalElements").asLong());
        assertEquals(2, page0.get("totalPages").asInt());
        assertEquals(0, page0.get("page").asInt());
        assertEquals(2, page0.get("size").asInt());
        assertTrue(page0.get("first").asBoolean());
        assertEquals(false, page0.get("last").asBoolean());
        assertEquals(2, page0.get("content").size());

        JsonNode first = page0.get("content").get(0);
        assertEquals(productB.toString(), first.get("productId").asText());
        assertEquals(nameB, first.get("productName").asText());
        assertEquals(4, first.get("quantitySold").asLong()); // 3 do P2 + 1 do P3
        assertMoney(first.get("revenue"), "80.00");

        JsonNode second = page0.get("content").get(1);
        assertEquals(productA.toString(), second.get("productId").asText());
        assertEquals(nameA, second.get("productName").asText());
        assertEquals(3, second.get("quantitySold").asLong()); // 2 do P1 + 1 do P3
        assertMoney(second.get("revenue"), "30.00");

        JsonNode page1 = getJson("/api/reports/top-products",
                "from", FROM, "to", TO, "page", "1", "size", "2");
        assertEquals(3, page1.get("totalElements").asLong());
        assertEquals(2, page1.get("totalPages").asInt());
        assertEquals(false, page1.get("first").asBoolean());
        assertTrue(page1.get("last").asBoolean());
        assertEquals(1, page1.get("content").size());
        JsonNode third = page1.get("content").get(0);
        assertEquals(productC.toString(), third.get("productId").asText());
        assertEquals(1, third.get("quantitySold").asLong());
        assertMoney(third.get("revenue"), "5.00");

        // Página além do fim.
        JsonNode beyond = getJson("/api/reports/top-products",
                "from", FROM, "to", TO, "page", "9", "size", "2");
        assertEquals(0, beyond.get("content").size());
        assertEquals(3, beyond.get("totalElements").asLong());
        assertEquals(false, beyond.get("first").asBoolean());
        assertTrue(beyond.get("last").asBoolean());

        // Início inclusivo: uma janela que começa exatamente em 03-04T00:00:00Z inclui o P4.
        JsonNode boundary = getJson("/api/reports/top-products",
                "from", "2001-03-04T00:00:00Z", "to", "2001-03-05T00:00:00Z");
        assertEquals(1, boundary.get("totalElements").asLong());
        assertEquals(productA.toString(), boundary.get("content").get(0).get("productId").asText());
        assertEquals(5, boundary.get("content").get(0).get("quantitySold").asLong());
        assertMoney(boundary.get("content").get(0).get("revenue"), "50.00");

        // Empate de faturamento (10,00 cada): ordenação por product_id ASC.
        // O PostgreSQL compara UUID como bytes sem sinal (equivale à ordem
        // lexicográfica da representação hexadecimal), diferente de UUID.compareTo do Java.
        JsonNode tie = getJson("/api/reports/top-products",
                "from", "2001-04-01T00:00:00Z", "to", "2001-04-02T00:00:00Z");
        assertEquals(2, tie.get("totalElements").asLong());
        String expectedFirst = productA.toString().compareTo(productB.toString()) < 0
                ? productA.toString()
                : productB.toString();
        String expectedSecond = expectedFirst.equals(productA.toString())
                ? productB.toString()
                : productA.toString();
        assertEquals(expectedFirst, tie.get("content").get(0).get("productId").asText());
        assertEquals(expectedSecond, tie.get("content").get(1).get("productId").asText());
        assertMoney(tie.get("content").get(0).get("revenue"), "10.00");
        assertMoney(tie.get("content").get(1).get("revenue"), "10.00");

        // Ausência de dados no período.
        JsonNode empty = getJson("/api/reports/top-products", "from", EMPTY_FROM, "to", EMPTY_TO);
        assertEquals(0, empty.get("totalElements").asLong());
        assertEquals(0, empty.get("totalPages").asInt());
        assertEquals(0, empty.get("content").size());
        assertTrue(empty.get("first").asBoolean());
        assertTrue(empty.get("last").asBoolean());
    }

    @Test
    void faturamentoPorDiaEMesComPaginacaoEContagem() throws Exception {
        // Por dia, página 0 com tamanho 1: 03-01 = 25,00 (1 pedido).
        JsonNode day0 = getJson("/api/reports/revenue",
                "from", FROM, "to", TO, "granularity", "day", "page", "0", "size", "1");
        assertEquals(2, day0.get("totalElements").asLong());
        assertEquals(2, day0.get("totalPages").asInt());
        assertTrue(day0.get("first").asBoolean());
        assertEquals(false, day0.get("last").asBoolean());
        assertEquals(1, day0.get("content").size());
        assertEquals("2001-03-01", day0.get("content").get(0).get("period").asText());
        assertMoney(day0.get("content").get(0).get("revenue"), "25.00");
        assertEquals(1, day0.get("content").get(0).get("orderCount").asLong());

        // Página 1: 03-02 = 60,00 + 30,00 = 90,00 (2 pedidos). PENDING/REJECTED não entram.
        JsonNode day1 = getJson("/api/reports/revenue",
                "from", FROM, "to", TO, "granularity", "day", "page", "1", "size", "1");
        assertEquals(2, day1.get("totalElements").asLong());
        assertEquals(false, day1.get("first").asBoolean());
        assertTrue(day1.get("last").asBoolean());
        assertEquals("2001-03-02", day1.get("content").get(0).get("period").asText());
        assertMoney(day1.get("content").get(0).get("revenue"), "90.00");
        assertEquals(2, day1.get("content").get(0).get("orderCount").asLong());

        // Por mês: tudo em 2001-03 = 25 + 60 + 30 = 115,00 (3 pedidos).
        JsonNode month = getJson("/api/reports/revenue",
                "from", FROM, "to", TO, "granularity", "month");
        assertEquals(1, month.get("totalElements").asLong());
        assertEquals(1, month.get("totalPages").asInt());
        assertEquals(1, month.get("content").size());
        assertEquals("2001-03-01", month.get("content").get(0).get("period").asText());
        assertMoney(month.get("content").get(0).get("revenue"), "115.00");
        assertEquals(3, month.get("content").get(0).get("orderCount").asLong());

        // Granularidade padrão é "day"; limite inferior inclusivo em 03-04.
        JsonNode boundary = getJson("/api/reports/revenue",
                "from", "2001-03-04T00:00:00Z", "to", "2001-03-05T00:00:00Z");
        assertEquals(1, boundary.get("totalElements").asLong());
        assertEquals("2001-03-04", boundary.get("content").get(0).get("period").asText());
        assertMoney(boundary.get("content").get(0).get("revenue"), "50.00");
        assertEquals(1, boundary.get("content").get(0).get("orderCount").asLong());

        // Ausência de dados.
        JsonNode empty = getJson("/api/reports/revenue",
                "from", EMPTY_FROM, "to", EMPTY_TO, "granularity", "month");
        assertEquals(0, empty.get("totalElements").asLong());
        assertEquals(0, empty.get("totalPages").asInt());
        assertEquals(0, empty.get("content").size());
        assertTrue(empty.get("first").asBoolean());
        assertTrue(empty.get("last").asBoolean());
    }

    @Test
    void ticketMedioPorPeriodoERegiao() throws Exception {
        // Todas as regiões: 115,00 / 3 = 38,333... -> 38,33 (HALF_UP).
        JsonNode overall = getJson("/api/reports/average-ticket", "from", FROM, "to", TO);
        assertTrue(overall.get("region").isNull());
        assertEquals(3, overall.get("orderCount").asLong());
        assertMoney(overall.get("totalRevenue"), "115.00");
        assertMoney(overall.get("averageTicket"), "38.33");

        // SUL: (25 + 30) / 2 = 27,50.
        JsonNode sul = getJson("/api/reports/average-ticket", "from", FROM, "to", TO, "region", "SUL");
        assertEquals("SUL", sul.get("region").asText());
        assertEquals(2, sul.get("orderCount").asLong());
        assertMoney(sul.get("totalRevenue"), "55.00");
        assertMoney(sul.get("averageTicket"), "27.50");

        // Espaços nas bordas são removidos.
        JsonNode sulTrim = getJson("/api/reports/average-ticket", "from", FROM, "to", TO, "region", "  SUL  ");
        assertEquals("SUL", sulTrim.get("region").asText());
        assertMoney(sulTrim.get("averageTicket"), "27.50");

        // NORTE: só o P2 (o P4 está fora da janela) -> 60,00.
        JsonNode norte = getJson("/api/reports/average-ticket", "from", FROM, "to", TO, "region", "NORTE");
        assertEquals(1, norte.get("orderCount").asLong());
        assertMoney(norte.get("totalRevenue"), "60.00");
        assertMoney(norte.get("averageTicket"), "60.00");

        // Região sem pedidos.
        JsonNode inexistente = getJson("/api/reports/average-ticket",
                "from", FROM, "to", TO, "region", "REGIAO-INEXISTENTE");
        assertEquals(0, inexistente.get("orderCount").asLong());
        assertMoney(inexistente.get("totalRevenue"), "0.00");
        assertMoney(inexistente.get("averageTicket"), "0.00");

        // Tentativa de injeção de SQL no parâmetro: tratada como valor literal, sem erro.
        JsonNode injection = getJson("/api/reports/average-ticket",
                "from", FROM, "to", TO, "region", "SUL' OR '1'='1");
        assertEquals(0, injection.get("orderCount").asLong());
        assertMoney(injection.get("totalRevenue"), "0.00");
        assertMoney(injection.get("averageTicket"), "0.00");

        // Limite inferior inclusivo em 03-04: apenas o P4 (50,00).
        JsonNode boundary = getJson("/api/reports/average-ticket",
                "from", "2001-03-04T00:00:00Z", "to", "2001-03-05T00:00:00Z");
        assertEquals(1, boundary.get("orderCount").asLong());
        assertMoney(boundary.get("totalRevenue"), "50.00");
        assertMoney(boundary.get("averageTicket"), "50.00");

        // Período sem dados.
        JsonNode empty = getJson("/api/reports/average-ticket", "from", EMPTY_FROM, "to", EMPTY_TO);
        assertEquals(0, empty.get("orderCount").asLong());
        assertMoney(empty.get("totalRevenue"), "0.00");
        assertMoney(empty.get("averageTicket"), "0.00");
    }

    @Test
    void validacaoDosParametrosDosRelatorios() throws Exception {
        assertEquals("MISSING_PARAMETER",
                error("/api/reports/top-products", 400, "to", TO).get("code").asText());
        assertEquals("MISSING_PARAMETER",
                error("/api/reports/average-ticket", 400, "from", FROM).get("code").asText());
        assertEquals("INVALID_PARAMETER",
                error("/api/reports/revenue", 400, "from", "01/03/2001", "to", TO).get("code").asText());
        assertEquals("INVALID_PERIOD",
                error("/api/reports/revenue", 400, "from", TO, "to", FROM).get("code").asText());
        assertEquals("INVALID_PERIOD",
                error("/api/reports/average-ticket", 400, "from", FROM, "to", FROM).get("code").asText());
        assertEquals("INVALID_PARAMETER",
                error("/api/reports/revenue", 400, "from", FROM, "to", TO, "granularity", "year").get("code").asText());
        assertEquals("INVALID_PAGE",
                error("/api/reports/top-products", 400, "from", FROM, "to", TO, "page", "-1").get("code").asText());
        assertEquals("INVALID_PAGE_SIZE",
                error("/api/reports/top-products", 400, "from", FROM, "to", TO, "size", "101").get("code").asText());
        assertEquals("INVALID_PARAMETER",
                error("/api/reports/top-products", 400, "from", FROM, "to", TO, "page", "abc").get("code").asText());
    }

    // ------------------------------------------------------------------
    // Apoio
    // ------------------------------------------------------------------

    private JsonNode getJson(String path, String... queryParams) throws Exception {
        String body = withQuery(given(), queryParams)
                .when().get(path)
                .then().statusCode(200)
                .extract().asString();
        return objectMapper.readTree(body);
    }

    private JsonNode error(String path, int expectedStatus, String... queryParams) throws Exception {
        String body = withQuery(given(), queryParams)
                .when().get(path)
                .then().statusCode(expectedStatus)
                .extract().asString();
        return objectMapper.readTree(body);
    }

    private static RequestSpecification withQuery(RequestSpecification spec, String... queryParams) {
        RequestSpecification result = spec;
        for (int i = 0; i < queryParams.length; i += 2) {
            result = result.queryParam(queryParams[i], queryParams[i + 1]);
        }
        return result;
    }

    private static void assertMoney(JsonNode actual, String expected) {
        assertEquals(0, actual.decimalValue().compareTo(new BigDecimal(expected)),
                "Esperado " + expected + " mas foi " + actual.asText());
    }

    private static UUID createProduct(String name, String price) {
        String body = """
                {"name":"%s","category":"cat-relatorios","price":%s,"initialStock":1}
                """.formatted(name, price);
        String id = given().contentType(ContentType.JSON).body(body)
                .when().post("/api/products")
                .then().statusCode(201)
                .extract().path("id");
        return UUID.fromString(id);
    }
}
