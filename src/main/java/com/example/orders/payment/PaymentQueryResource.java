package com.example.orders.payment;

import com.example.orders.common.error.NotFoundException;
import com.example.orders.common.http.QueryParams;
import com.example.orders.customer.CurrentCustomerService;
import com.example.orders.customer.Customer;
import com.example.orders.order.Order;
import com.example.orders.order.OrderRepository;
import com.example.orders.payment.dto.PaymentResponse;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.UUID;

/** Consulta da cobrança de um pedido, com controle de acesso por cliente. */
@Path("/api/orders/{orderId}/payment")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Pagamentos", description = "Consulta de cobrança do pedido")
public class PaymentQueryResource {

    private final PaymentService paymentService;
    private final OrderRepository orders;
    private final CurrentCustomerService currentCustomerService;

    @Inject
    public PaymentQueryResource(PaymentService paymentService, OrderRepository orders,
                                CurrentCustomerService currentCustomerService) {
        this.paymentService = paymentService;
        this.orders = orders;
        this.currentCustomerService = currentCustomerService;
    }

    @GET
    @RolesAllowed({"customer", "support", "admin"})
    @Operation(summary = "Consulta o pagamento de um pedido (cliente vê apenas os próprios pedidos)")
    public PaymentResponse getByOrder(@PathParam("orderId") String orderId) {
        UUID id = QueryParams.uuid(orderId, "orderId");
        Order order = orders.findByIdWithItems(id)
                .orElseThrow(() -> new NotFoundException("ORDER_NOT_FOUND", "Pedido não encontrado: " + id));
        if (!currentCustomerService.isStaff()) {
            Customer current = currentCustomerService.requireCurrent();
            if (!order.getCustomerId().equals(current.getId())) {
                throw new NotFoundException("ORDER_NOT_FOUND", "Pedido não encontrado: " + id);
            }
        }
        return paymentService.findByOrderId(id)
                .orElseThrow(() -> new NotFoundException("PAYMENT_NOT_FOUND", "Pagamento não encontrado para o pedido: " + id));
    }
}
