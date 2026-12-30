package com.example.orders.order;

/** Resultado do processamento de um evento {@code order.created}. */
public enum SettlementOutcome {
    /** Estoque reservado; pedido aguardando pagamento (evento payment.requested enfileirado). */
    PAYMENT_PENDING,
    /** Estoque insuficiente: pedido rejeitado, nenhuma reserva criada. */
    REJECTED,
    /** Evento já processado anteriormente (duplicata); nenhum efeito. */
    DUPLICATE,
    /** Pedido já estava em estado final; evento registrado como processado sem novo efeito. */
    ALREADY_SETTLED
}
