package com.example.orders.order;

import com.example.orders.common.error.InvalidRequestException;
import com.example.orders.common.http.PageRequest;
import com.example.orders.common.http.PageResponse;
import com.example.orders.common.http.QueryParams;
import com.example.orders.order.dto.CreateOrderRequest;
import com.example.orders.order.dto.OrderCreationResult;
import com.example.orders.order.dto.OrderFeedResponse;
import com.example.orders.order.dto.OrderHistoryResponse;
import com.example.orders.order.dto.OrderResponse;
import com.example.orders.order.dto.OrderSummaryResponse;
import jakarta.annotation.security.RolesAllowed;
import jakarta.validation.Valid;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.net.URI;
import java.util.List;
import java.util.Locale;

@Path("/api/orders")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Pedidos", description = "Criação, consulta, histórico, cancelamento e feed de pedidos")
public class OrderResource {

    private final OrderService orderService;

    public OrderResource(OrderService orderService) {
        this.orderService = orderService;
    }

    @POST
    @RolesAllowed({"customer", "admin"})
    @Operation(summary = "Cria um pedido (PENDING). Aceita Idempotency-Key opcional para retries seguros")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response create(@Valid CreateOrderRequest request,
                           @HeaderParam("Idempotency-Key") String idempotencyKey,
                           @Context UriInfo uriInfo) {
        OrderCreationResult result = orderService.create(request, idempotencyKey);
        URI location = uriInfo.getAbsolutePathBuilder().path(result.order().id().toString()).build();
        Response.ResponseBuilder builder = Response.created(location).entity(result.order());
        if (result.replayed()) {
            builder.header("Idempotent-Replayed", "true");
        }
        return builder.build();
    }

    @GET
    @Path("/{id}")
    @RolesAllowed({"customer", "support", "admin"})
    @Operation(summary = "Consulta um pedido por ID (cliente vê os próprios; admin/support veem todos)")
    public OrderResponse getById(@PathParam("id") String id) {
        return orderService.findById(QueryParams.uuid(id, "id"));
    }

    @GET
    @Path("/{id}/history")
    @RolesAllowed({"customer", "support", "admin"})
    @Operation(summary = "Histórico de transições de estado do pedido")
    public List<OrderHistoryResponse> history(@PathParam("id") String id) {
        return orderService.history(QueryParams.uuid(id, "id"));
    }

    @POST
    @Path("/{id}/cancel")
    @RolesAllowed({"customer", "support", "admin"})
    @Operation(summary = "Cancela um pedido em PENDING ou PAYMENT_PENDING, liberando reservas de estoque")
    public OrderResponse cancel(@PathParam("id") String id, @QueryParam("reason") String reason) {
        return orderService.cancel(QueryParams.uuid(id, "id"), reason);
    }

    @GET
    @RolesAllowed({"customer", "support", "admin"})
    @Operation(summary = "Lista pedidos com paginação offset e filtro opcional por status")
    public PageResponse<OrderSummaryResponse> list(
            @QueryParam("page") String page,
            @QueryParam("size") String size,
            @QueryParam("status") String status) {
        PageRequest pageRequest = new PageRequest(
                QueryParams.intValue(page, 0, "page"),
                QueryParams.intValue(size, PageRequest.DEFAULT_SIZE, "size"));
        return orderService.list(parseStatus(status), pageRequest);
    }

    @GET
    @Path("/feed")
    @RolesAllowed({"customer", "support", "admin"})
    @Operation(summary = "Lista pedidos com paginação por cursor (keyset), estável sob inserções concorrentes")
    public OrderFeedResponse feed(
            @QueryParam("cursor") String cursor,
            @QueryParam("limit") String limit,
            @QueryParam("status") String status) {
        return orderService.feed(parseStatus(status), cursor, QueryParams.intValue(limit, PageRequest.DEFAULT_SIZE, "limit"));
    }

    private static OrderStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OrderStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("INVALID_PARAMETER",
                    "O parâmetro 'status' deve ser PENDING, PAYMENT_PENDING, CONFIRMED, REJECTED, CANCELLED ou EXPIRED.");
        }
    }
}
