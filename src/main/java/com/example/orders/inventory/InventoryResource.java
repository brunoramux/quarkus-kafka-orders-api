package com.example.orders.inventory;

import com.example.orders.common.http.QueryParams;
import com.example.orders.inventory.dto.StockMovementResponse;
import com.example.orders.inventory.dto.StockResponse;
import com.example.orders.inventory.dto.UpdateStockRequest;
import jakarta.annotation.security.RolesAllowed;
import jakarta.validation.Valid;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;
import java.util.UUID;

@Path("/api/products/{productId}/stock")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Estoque", description = "Saldo, reservas, ledger e reposição de estoque")
public class InventoryResource {

    private final InventoryService inventoryService;

    public InventoryResource(InventoryService inventoryService) {
        this.inventoryService = inventoryService;
    }

    @GET
    @Operation(summary = "Consulta saldo físico, reservado e disponível de um produto")
    public StockResponse getStock(@PathParam("productId") String productId) {
        UUID id = QueryParams.uuid(productId, "productId");
        return inventoryService.getStock(id);
    }

    @PUT
    @RolesAllowed({"admin", "operator"})
    @Operation(summary = "Define o saldo físico de estoque (não pode ficar abaixo do reservado)")
    public StockResponse setStock(@PathParam("productId") String productId, @Valid UpdateStockRequest request) {
        UUID id = QueryParams.uuid(productId, "productId");
        return inventoryService.setStock(id, request.quantity());
    }

    @GET
    @Path("/movements")
    @RolesAllowed({"admin", "operator", "analyst"})
    @Operation(summary = "Lista o histórico de movimentações de estoque do produto")
    public List<StockMovementResponse> movements(@PathParam("productId") String productId) {
        return inventoryService.listMovements(QueryParams.uuid(productId, "productId"));
    }
}
