package com.example.orders.order;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderDomainTest {

    private static final Instant T0 = Instant.parse("2026-01-10T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-01-10T10:05:00Z");
    private static final UUID CUSTOMER = UUID.randomUUID();

    private static Order newOrder() {
        return Order.place(UUID.randomUUID(), CUSTOMER, "SUL",
                List.of(new OrderLine(UUID.randomUUID(), new BigDecimal("10.00"), 1)), "customer:test", T0);
    }

    @Test
    void criaPedidoPendingComTotalCalculadoEPrecoSnapshot() {
        UUID productA = UUID.randomUUID();
        UUID productB = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        Order order = Order.place(orderId, CUSTOMER, "SUL", List.of(
                new OrderLine(productA, new BigDecimal("19.90"), 2),
                new OrderLine(productB, new BigDecimal("5.00"), 3)), "customer:test", T0);

        assertEquals(orderId, order.getId());
        assertEquals(CUSTOMER, order.getCustomerId());
        assertEquals(OrderStatus.PENDING, order.getStatus());
        assertEquals("SUL", order.getRegion());
        assertEquals(new BigDecimal("54.80"), order.getTotalAmount()); // 39.80 + 15.00
        assertEquals(T0, order.getCreatedAt());
        assertEquals(T0, order.getUpdatedAt());
        assertNull(order.getConfirmedAt());
        assertNull(order.getRejectionReason());
        assertEquals(2, order.getItems().size());
        assertEquals(1, order.getHistory().size());
        assertEquals(OrderStatus.PENDING, order.getHistory().get(0).getToStatus());

        OrderItem itemA = order.getItems().get(0);
        assertEquals(productA, itemA.getProductId());
        assertEquals(new BigDecimal("19.90"), itemA.getUnitPrice());
        assertEquals(2, itemA.getQuantity());
        assertEquals(new BigDecimal("39.80"), itemA.getLineTotal());

        OrderItem itemB = order.getItems().get(1);
        assertEquals(new BigDecimal("15.00"), itemB.getLineTotal());
    }

    @Test
    void precoComCasasDecimaisExcedentesERejeitado() {
        assertThrows(ArithmeticException.class, () -> Order.place(UUID.randomUUID(), CUSTOMER, "SUL",
                List.of(new OrderLine(UUID.randomUUID(), new BigDecimal("1.999"), 1)), "test", T0));
    }

    @Test
    void pedidoSemItensERejeitado() {
        assertThrows(IllegalArgumentException.class, () -> Order.place(UUID.randomUUID(), CUSTOMER, "SUL", List.of(), "test", T0));
        assertThrows(IllegalArgumentException.class, () -> Order.place(UUID.randomUUID(), CUSTOMER, "SUL", null, "test", T0));
    }

    @Test
    void quantidadeNaoPositivaERejeitada() {
        assertThrows(IllegalArgumentException.class, () -> Order.place(UUID.randomUUID(), CUSTOMER, "SUL",
                List.of(new OrderLine(UUID.randomUUID(), new BigDecimal("10.00"), 0)), "test", T0));
        assertThrows(IllegalArgumentException.class, () -> Order.place(UUID.randomUUID(), CUSTOMER, "SUL",
                List.of(new OrderLine(UUID.randomUUID(), new BigDecimal("10.00"), -1)), "test", T0));
    }

    @Test
    void fluxoFelizPendingPagamentoConfirmadoRegistraHistorico() {
        Order order = newOrder();
        order.beginPayment("system:settlement", T0);
        assertEquals(OrderStatus.PAYMENT_PENDING, order.getStatus());

        order.confirm("system:payment", T1);

        assertEquals(OrderStatus.CONFIRMED, order.getStatus());
        assertEquals(T1, order.getConfirmedAt());
        assertEquals(T1, order.getUpdatedAt());
        assertEquals(T0, order.getCreatedAt());
        assertNull(order.getRejectionReason());
        assertEquals(List.of(OrderStatus.PENDING, OrderStatus.PAYMENT_PENDING, OrderStatus.CONFIRMED),
                order.getHistory().stream().map(OrderStatusHistory::getToStatus).toList());
        assertEquals("system:payment", order.getHistory().get(2).getChangedBy());
    }

    @Test
    void confirmarSemReservarPagamentoEInvalido() {
        Order order = newOrder();
        assertThrows(IllegalStateException.class, () -> order.confirm("system", T1));
    }

    @Test
    void rejeitarPreencheMotivoSemConfirmedAt() {
        Order order = newOrder();
        order.reject("Estoque insuficiente para o produto X", "system:settlement", T1);

        assertEquals(OrderStatus.REJECTED, order.getStatus());
        assertEquals("Estoque insuficiente para o produto X", order.getRejectionReason());
        assertNull(order.getConfirmedAt());
        assertEquals(T1, order.getUpdatedAt());
    }

    @Test
    void rejeitarPorPagamentoRecusadoAPartirDePaymentPending() {
        Order order = newOrder();
        order.beginPayment("system", T0);
        order.reject("Pagamento recusado", "system:payment", T1);

        assertEquals(OrderStatus.REJECTED, order.getStatus());
        assertEquals("Pagamento recusado", order.getRejectionReason());
        assertNull(order.getConfirmedAt());
    }

    @Test
    void motivoDeRejeicaoEhLimitadoA255Caracteres() {
        Order order = newOrder();
        String motivoLongo = "x".repeat(400);

        order.reject(motivoLongo, "test", T1);

        assertEquals(255, order.getRejectionReason().length());
        assertTrue(motivoLongo.startsWith(order.getRejectionReason()));
    }

    @Test
    void motivoEmBrancoRecebeTextoPadrao() {
        Order order = newOrder();
        order.reject("   ", "test", T1);
        assertEquals("Estoque insuficiente", order.getRejectionReason());
    }

    @Test
    void cancelarPermitidoEmPendingOuPaymentPending() {
        Order pending = newOrder();
        pending.cancel("desisti", "customer:1", T0);
        assertEquals(OrderStatus.CANCELLED, pending.getStatus());
        assertEquals(OrderStatus.CANCELLED, pending.getHistory().get(1).getToStatus());

        Order paying = newOrder();
        paying.beginPayment("system", T0);
        paying.cancel("desisti", "customer:1", T1);
        assertEquals(OrderStatus.CANCELLED, paying.getStatus());
        assertNull(paying.getConfirmedAt());
    }

    @Test
    void expirarSomenteAPartirDePaymentPending() {
        Order paying = newOrder();
        paying.beginPayment("system", T0);
        paying.expire("prazo", "system:expiry", T1);
        assertEquals(OrderStatus.EXPIRED, paying.getStatus());
        assertEquals("prazo", paying.getHistory().get(2).getReason());

        assertThrows(IllegalStateException.class, () -> newOrder().expire("prazo", "system", T1));
    }

    @Test
    void estadosFinaisSaoTerminais() {
        Order confirmado = newOrder();
        confirmado.beginPayment("system", T0);
        confirmado.confirm("system", T1);
        assertThrows(IllegalStateException.class, () -> confirmado.confirm("system", T1));
        assertThrows(IllegalStateException.class, () -> confirmado.reject("motivo", "system", T1));
        assertThrows(IllegalStateException.class, () -> confirmado.cancel("motivo", "system", T1));

        Order rejeitado = newOrder();
        rejeitado.reject("sem estoque", "system", T1);
        assertThrows(IllegalStateException.class, () -> rejeitado.confirm("system", T1));
        assertThrows(IllegalStateException.class, () -> rejeitado.reject("de novo", "system", T1));
        assertThrows(IllegalStateException.class, () -> rejeitado.cancel("motivo", "system", T1));
    }
}
