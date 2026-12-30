package com.example.orders.reporting.dto;

import java.math.BigDecimal;

/**
 * Ticket médio dos pedidos confirmados no período. Quando {@code region} é
 * {@code null}, considera todas as regiões; quando informado, apenas aquela
 * região. Sem pedidos, {@code orderCount = 0} e valores zerados.
 */
public record AverageTicketReport(
        String region,
        long orderCount,
        BigDecimal totalRevenue,
        BigDecimal averageTicket) {
}
