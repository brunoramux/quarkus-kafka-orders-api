package com.example.orders.product;

import com.example.orders.common.http.PageRequest;
import com.example.orders.common.http.PageResponse;
import com.example.orders.common.http.QueryParams;
import com.example.orders.product.dto.CreateProductRequest;
import com.example.orders.product.dto.ProductResponse;
import com.example.orders.product.dto.UpdateProductRequest;
import jakarta.annotation.security.RolesAllowed;
import jakarta.validation.Valid;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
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

@Path("/api/products")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Produtos", description = "Catálogo de produtos (leituras usam cache-aside no Redis)")
public class ProductResource {

    private final ProductService productService;

    public ProductResource(ProductService productService) {
        this.productService = productService;
    }

    @POST
    @RolesAllowed({"admin", "operator"})
    @Operation(summary = "Cria um produto com estoque inicial")
    public Response create(@Valid CreateProductRequest request, @Context UriInfo uriInfo) {
        ProductResponse created = productService.create(request);
        URI location = uriInfo.getAbsolutePathBuilder().path(created.id().toString()).build();
        return Response.created(location).entity(created).build();
    }

    @GET
    @Path("/{id}")
    @Operation(summary = "Consulta um produto por ID (cache-aside)")
    public ProductResponse getById(@PathParam("id") String id) {
        return productService.findById(QueryParams.uuid(id, "id"));
    }

    @GET
    @Operation(summary = "Lista produtos com paginação, filtro opcional por categoria e situação")
    public PageResponse<ProductResponse> list(
            @QueryParam("page") String page,
            @QueryParam("size") String size,
            @QueryParam("category") String category,
            @QueryParam("active") String active) {
        ProductCatalogQuery query = new ProductCatalogQuery(
                new PageRequest(
                        QueryParams.intValue(page, 0, "page"),
                        QueryParams.intValue(size, PageRequest.DEFAULT_SIZE, "size")),
                category,
                QueryParams.booleanValue(active, "active"));
        return productService.list(query);
    }

    @PUT
    @Path("/{id}")
    @RolesAllowed({"admin", "operator"})
    @Operation(summary = "Atualiza os dados cadastrais de um produto e invalida o cache")
    public ProductResponse update(@PathParam("id") String id, @Valid UpdateProductRequest request) {
        return productService.update(QueryParams.uuid(id, "id"), request);
    }

    @DELETE
    @Path("/{id}")
    @RolesAllowed({"admin", "operator"})
    @Operation(summary = "Desativa um produto (soft delete) e invalida o cache")
    public Response deactivate(@PathParam("id") String id) {
        productService.deactivate(QueryParams.uuid(id, "id"));
        return Response.noContent().build();
    }
}
