package com.example.orders;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

@QuarkusTest
class ApplicationSmokeTest {

    @Test
    void healthReadyDeveEstarUp() {
        given()
                .when().get("/q/health/ready")
                .then()
                .statusCode(200)
                .body("status", equalTo("UP"));
    }

    @Test
    void openapiDeveExporOsPrincipaisEndpoints() {
        given()
                .when().get("/q/openapi")
                .then()
                .statusCode(200)
                .body(containsString("/api/products"))
                .body(containsString("/api/orders"))
                .body(containsString("/api/reports/top-products"));
    }

    @Test
    void metricasPrometheusDevemEstarDisponiveis() {
        given()
                .when().get("/q/metrics")
                .then()
                .statusCode(200)
                .body(containsString("jvm_memory_used_bytes"));
    }

    @Test
    void uuidInvalidoNoPathDeveRetornarErroPadronizado() {
        given()
                .header("X-Request-Id", "smoke-test-1")
                .when().get("/api/products/nao-e-uuid")
                .then()
                .statusCode(400)
                .body("code", equalTo("INVALID_PARAMETER"))
                .body("path", equalTo("/api/products/nao-e-uuid"))
                .body("requestId", equalTo("smoke-test-1"));
    }
}
