package com.example.orders.common.http;

import com.example.orders.common.error.InvalidRequestException;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/**
 * Parsing explícito de parâmetros de query/path para devolver sempre 400 com
 * código de erro consistente, em vez de depender da conversão automática do JAX-RS.
 */
public final class QueryParams {

    private QueryParams() {
    }

    public static int intValue(String raw, int defaultValue, String name) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new InvalidRequestException("INVALID_PARAMETER",
                    "O parâmetro '" + name + "' deve ser um número inteiro.");
        }
    }

    public static Boolean booleanValue(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.trim().toLowerCase()) {
            case "true" -> Boolean.TRUE;
            case "false" -> Boolean.FALSE;
            default -> throw new InvalidRequestException("INVALID_PARAMETER",
                    "O parâmetro '" + name + "' deve ser 'true' ou 'false'.");
        };
    }

    public static Instant instantValue(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidRequestException("MISSING_PARAMETER",
                    "O parâmetro '" + name + "' é obrigatório (data/hora ISO-8601 com offset, ex.: 2026-01-31T00:00:00Z).");
        }
        try {
            return OffsetDateTime.parse(raw.trim()).toInstant();
        } catch (DateTimeParseException e) {
            throw new InvalidRequestException("INVALID_PARAMETER",
                    "O parâmetro '" + name + "' deve estar no formato ISO-8601 com offset (ex.: 2026-01-31T00:00:00Z).");
        }
    }

    public static UUID uuid(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidRequestException("MISSING_PARAMETER", "O parâmetro '" + name + "' é obrigatório.");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("INVALID_PARAMETER", "O parâmetro '" + name + "' deve ser um UUID válido.");
        }
    }
}
