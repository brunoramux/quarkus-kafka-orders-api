package com.example.orders.reporting;

import com.example.orders.common.http.PageRequest;
import com.example.orders.common.http.PageResponse;
import com.example.orders.common.http.QueryParams;
import com.example.orders.reporting.dto.AverageTicketReport;
import com.example.orders.reporting.dto.RevenueReport;
import com.example.orders.reporting.dto.TopProductReport;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.time.Instant;

/**
 * Relatórios somente leitura sobre pedidos CONFIRMED.
 * Período sempre no formato {@code [from, to)} com instantes ISO-8601 (ex.: 2026-01-01T00:00:00Z).
 */
@Path("/api/reports")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed({"admin", "analyst"})
@Tag(name = "Relatórios", description = "Relatórios analíticos com SQL nativo parametrizado")
public class ReportingResource {

    private final ReportingService reportingService;

    public ReportingResource(ReportingService reportingService) {
        this.reportingService = reportingService;
    }

    @GET
    @Path("/top-products")
    @Operation(summary = "Produtos mais vendidos no período (pedidos CONFIRMED), paginado")
    public PageResponse<TopProductReport> topProducts(
            @QueryParam("from") String from,
            @QueryParam("to") String to,
            @QueryParam("page") String page,
            @QueryParam("size") String size) {
        return reportingService.topProducts(
                QueryParams.instantValue(from, "from"),
                QueryParams.instantValue(to, "to"),
                new PageRequest(
                        QueryParams.intValue(page, 0, "page"),
                        QueryParams.intValue(size, PageRequest.DEFAULT_SIZE, "size")));
    }

    @GET
    @Path("/revenue")
    @Operation(summary = "Faturamento por dia ou mês no período, paginado")
    public PageResponse<RevenueReport> revenue(
            @QueryParam("from") String from,
            @QueryParam("to") String to,
            @QueryParam("granularity") String granularity,
            @QueryParam("page") String page,
            @QueryParam("size") String size) {
        return reportingService.revenue(
                QueryParams.instantValue(from, "from"),
                QueryParams.instantValue(to, "to"),
                RevenueGranularity.parse(granularity),
                new PageRequest(
                        QueryParams.intValue(page, 0, "page"),
                        QueryParams.intValue(size, PageRequest.DEFAULT_SIZE, "size")));
    }

    @GET
    @Path("/average-ticket")
    @Operation(summary = "Ticket médio no período, opcionalmente filtrado por região (region)")
    public AverageTicketReport averageTicket(
            @QueryParam("from") String from,
            @QueryParam("to") String to,
            @QueryParam("region") String region) {
        return reportingService.averageTicket(
                QueryParams.instantValue(from, "from"),
                QueryParams.instantValue(to, "to"),
                region);
    }
}
