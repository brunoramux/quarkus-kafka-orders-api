package com.example.orders.customer;

import io.quarkus.security.Authenticated;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.time.Instant;
import java.util.UUID;

/** Perfil do cliente autenticado (funciona tanto com OIDC quanto com autenticação própria). */
@Path("/api/me")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Clientes", description = "Perfil do cliente vinculado à identidade autenticada")
public class CustomerResource {

    public record CustomerResponse(UUID id, String email, String name, Instant createdAt) {
    }

    private final CurrentCustomerService currentCustomerService;

    public CustomerResource(CurrentCustomerService currentCustomerService) {
        this.currentCustomerService = currentCustomerService;
    }

    @GET
    @Operation(summary = "Retorna o perfil do cliente atual (provisionado automaticamente na primeira chamada)")
    public CustomerResponse me() {
        Customer customer = currentCustomerService.requireCurrent();
        return new CustomerResponse(customer.getId(), customer.getEmail(), customer.getName(), customer.getCreatedAt());
    }
}
