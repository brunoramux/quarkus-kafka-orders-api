package com.example.orders.reporting;

import com.example.orders.reporting.dto.AverageTicketReport;
import com.example.orders.reporting.dto.RevenueReport;
import com.example.orders.reporting.dto.TopProductReport;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Consultas de relatório em SQL nativo via {@link EntityManager#createNativeQuery(String)}.
 *
 * <p>Regras invariaveis:
 * <ul>
 *   <li>todos os valores recebidos do usuário entram como parâmetros vinculados
 *       ({@code :from}, {@code :to}, {@code :limit}, {@code :offset},
 *       {@code :granularity}, {@code :region}); nenhum valor é concatenado no SQL;</li>
 *   <li>somente pedidos {@code CONFIRMED} entram nos relatórios, atribuídos ao
 *       instante {@code confirmed_at};</li>
 *   <li>o período é sempre {@code [from, to)} — início inclusivo, fim exclusivo;</li>
 *   <li>o resultado é mapeado explicitamente para DTOs ({@code Object[]} -> record),
 *       sem carregar entidades gerenciadas.</li>
 * </ul>
 */
@ApplicationScoped
public class ReportQueries {

    private static final String TOP_PRODUCTS_SQL = """
            SELECT oi.product_id,
                   p.name AS product_name,
                   SUM(oi.quantity) AS quantity_sold,
                   SUM(oi.line_total) AS revenue
            FROM order_items oi
            JOIN orders o ON o.id = oi.order_id
            JOIN products p ON p.id = oi.product_id
            WHERE o.status = 'CONFIRMED'
              AND o.confirmed_at >= :from
              AND o.confirmed_at < :to
            GROUP BY oi.product_id, p.name
            ORDER BY SUM(oi.line_total) DESC, oi.product_id ASC
            LIMIT :limit OFFSET :offset
            """;

    private static final String TOP_PRODUCTS_COUNT_SQL = """
            SELECT COUNT(*)
            FROM (
                SELECT oi.product_id
                FROM order_items oi
                JOIN orders o ON o.id = oi.order_id
                WHERE o.status = 'CONFIRMED'
                  AND o.confirmed_at >= :from
                  AND o.confirmed_at < :to
                GROUP BY oi.product_id
            ) grouped
            """;

    private static final String REVENUE_SQL = """
            SELECT period, SUM(total_amount) AS revenue, COUNT(*) AS order_count
            FROM (
                SELECT CAST(date_trunc(:granularity, (o.confirmed_at AT TIME ZONE 'UTC')) AS date) AS period,
                       o.total_amount
                FROM orders o
                WHERE o.status = 'CONFIRMED'
                  AND o.confirmed_at >= :from
                  AND o.confirmed_at < :to
            ) confirmed
            GROUP BY period
            ORDER BY period ASC
            LIMIT :limit OFFSET :offset
            """;

    private static final String REVENUE_COUNT_SQL = """
            SELECT COUNT(DISTINCT CAST(date_trunc(:granularity, (o.confirmed_at AT TIME ZONE 'UTC')) AS date))
            FROM orders o
            WHERE o.status = 'CONFIRMED'
              AND o.confirmed_at >= :from
              AND o.confirmed_at < :to
            """;

    private static final String AVERAGE_TICKET_SQL = """
            SELECT COALESCE(AVG(o.total_amount), 0) AS average_ticket,
                   COALESCE(SUM(o.total_amount), 0) AS total_revenue,
                   COUNT(*) AS order_count
            FROM orders o
            WHERE o.status = 'CONFIRMED'
              AND o.confirmed_at >= :from
              AND o.confirmed_at < :to
            """;

    private static final String AVERAGE_TICKET_BY_REGION_SQL = AVERAGE_TICKET_SQL + "  AND o.region = :region\n";

    private final EntityManager entityManager;

    @Inject
    public ReportQueries(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    // ------------------------------------------------------------------
    // 1. Produtos mais vendidos
    // ------------------------------------------------------------------

    public List<TopProductReport> topProducts(Instant from, Instant to, int limit, long offset) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery(TOP_PRODUCTS_SQL)
                .setParameter("from", from)
                .setParameter("to", to)
                .setParameter("limit", limit)
                .setParameter("offset", offset)
                .getResultList();
        return rows.stream()
                .map(row -> new TopProductReport(
                        asUuid(row[0]),
                        (String) row[1],
                        ((Number) row[2]).longValue(),
                        asMoney(row[3])))
                .toList();
    }

    public long countTopProducts(Instant from, Instant to) {
        return ((Number) entityManager.createNativeQuery(TOP_PRODUCTS_COUNT_SQL)
                .setParameter("from", from)
                .setParameter("to", to)
                .getSingleResult()).longValue();
    }

    // ------------------------------------------------------------------
    // 2. Faturamento por dia ou mês
    // ------------------------------------------------------------------

    public List<RevenueReport> revenueByPeriod(Instant from, Instant to, RevenueGranularity granularity,
                                               int limit, long offset) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery(REVENUE_SQL)
                .setParameter("granularity", granularity.sqlValue())
                .setParameter("from", from)
                .setParameter("to", to)
                .setParameter("limit", limit)
                .setParameter("offset", offset)
                .getResultList();
        return rows.stream()
                .map(row -> new RevenueReport(
                        asLocalDate(row[0]),
                        asMoney(row[1]),
                        ((Number) row[2]).longValue()))
                .toList();
    }

    public long countRevenuePeriods(Instant from, Instant to, RevenueGranularity granularity) {
        return ((Number) entityManager.createNativeQuery(REVENUE_COUNT_SQL)
                .setParameter("granularity", granularity.sqlValue())
                .setParameter("from", from)
                .setParameter("to", to)
                .getSingleResult()).longValue();
    }

    // ------------------------------------------------------------------
    // 3. Ticket médio por período (e, opcionalmente, por região)
    // ------------------------------------------------------------------

    public AverageTicketReport averageTicket(Instant from, Instant to, String region) {
        Object[] row;
        if (region == null) {
            row = (Object[]) entityManager.createNativeQuery(AVERAGE_TICKET_SQL)
                    .setParameter("from", from)
                    .setParameter("to", to)
                    .getSingleResult();
        } else {
            row = (Object[]) entityManager.createNativeQuery(AVERAGE_TICKET_BY_REGION_SQL)
                    .setParameter("from", from)
                    .setParameter("to", to)
                    .setParameter("region", region)
                    .getSingleResult();
        }
        return new AverageTicketReport(
                region,
                ((Number) row[2]).longValue(),
                asMoney(row[1]),
                asMoney(row[0]));
    }

    // ------------------------------------------------------------------
    // Mapeamento defensivo dos tipos retornados pelo driver PostgreSQL
    // ------------------------------------------------------------------

    private static BigDecimal asMoney(Object value) {
        if (value == null) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal decimal = value instanceof BigDecimal bigDecimal ? bigDecimal : new BigDecimal(value.toString());
        return decimal.setScale(2, RoundingMode.HALF_UP);
    }

    private static UUID asUuid(Object value) {
        if (value instanceof UUID uuid) {
            return uuid;
        }
        return UUID.fromString(value.toString());
    }

    private static LocalDate asLocalDate(Object value) {
        if (value instanceof LocalDate localDate) {
            return localDate;
        }
        if (value instanceof Date date) {
            return date.toLocalDate();
        }
        throw new IllegalStateException("Tipo de data inesperado no relatório: " + value);
    }
}
