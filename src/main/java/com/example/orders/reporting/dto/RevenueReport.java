package com.example.orders.reporting.dto;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Faturamento e quantidade de pedidos confirmados em um dia ou mês.
 * {@code period} é a data inicial do agrupamento em UTC (para mês, dia 1).
 */
public record RevenueReport(
        LocalDate period,
        BigDecimal revenue,
        long orderCount) {
}
