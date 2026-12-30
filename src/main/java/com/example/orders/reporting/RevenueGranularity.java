package com.example.orders.reporting;

import com.example.orders.common.error.InvalidRequestException;

import java.util.Locale;

/** Granularidade aceita pelo relatório de faturamento. */
public enum RevenueGranularity {
    DAY,
    MONTH;

    /** Valor enviado como parâmetro vinculado para {@code date_trunc}. */
    public String sqlValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static RevenueGranularity parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return DAY;
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("INVALID_PARAMETER",
                    "O parâmetro 'granularity' deve ser 'day' ou 'month'.");
        }
    }
}
