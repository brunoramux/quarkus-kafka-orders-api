package com.example.orders.reporting;

import com.example.orders.common.error.InvalidRequestException;
import com.example.orders.common.http.PageRequest;
import com.example.orders.common.http.PageResponse;
import com.example.orders.reporting.dto.AverageTicketReport;
import com.example.orders.reporting.dto.RevenueReport;
import com.example.orders.reporting.dto.TopProductReport;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;

@ApplicationScoped
public class ReportingService {

    private final ReportQueries queries;

    @Inject
    public ReportingService(ReportQueries queries) {
        this.queries = queries;
    }

    public PageResponse<TopProductReport> topProducts(Instant from, Instant to, PageRequest page) {
        validatePeriod(from, to);
        var content = queries.topProducts(from, to, page.size(), page.offset());
        long total = queries.countTopProducts(from, to);
        return PageResponse.of(content, page.page(), page.size(), total);
    }

    public PageResponse<RevenueReport> revenue(Instant from, Instant to, RevenueGranularity granularity, PageRequest page) {
        validatePeriod(from, to);
        var content = queries.revenueByPeriod(from, to, granularity, page.size(), page.offset());
        long total = queries.countRevenuePeriods(from, to, granularity);
        return PageResponse.of(content, page.page(), page.size(), total);
    }

    public AverageTicketReport averageTicket(Instant from, Instant to, String region) {
        validatePeriod(from, to);
        String normalizedRegion = region == null || region.isBlank() ? null : region.trim();
        return queries.averageTicket(from, to, normalizedRegion);
    }

    private static void validatePeriod(Instant from, Instant to) {
        if (!from.isBefore(to)) {
            throw new InvalidRequestException("INVALID_PERIOD",
                    "O parâmetro 'from' deve ser anterior ao parâmetro 'to' (período [from, to)).");
        }
    }
}
