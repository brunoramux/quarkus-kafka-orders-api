package com.example.orders.payment;

import com.example.orders.order.OrderPaymentResultService;
import com.example.orders.messaging.event.PaymentCancelRequestedEvent;
import com.example.orders.messaging.event.PaymentRequestedEvent;
import com.example.orders.messaging.event.PaymentResultEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.smallrye.reactive.messaging.annotations.Blocking;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.faulttolerance.Retry;
import org.eclipse.microprofile.reactive.messaging.Incoming;
import org.jboss.logging.Logger;

/**
 * Consumidor do tópico {@code payment-events}. Um único método roteia pelo
 * campo {@code eventType}:
 * <ul>
 *   <li>{@code payment.requested} → cria a cobrança e, no gateway simulado, aprova;</li>
 *   <li>{@code payment.approved}/{@code payment.declined} → confirma/rejeita o pedido
 *       e consome/libera as reservas de estoque;</li>
 *   <li>{@code payment.cancel-requested} → cancela uma cobrança ainda pendente.</li>
 * </ul>
 * Mesmo tratamento de falhas do consumidor de pedidos: 3 retries e DLQ em
 * {@code payment-events-dlq}.
 */
@ApplicationScoped
public class PaymentEventsConsumer {

    private static final Logger LOG = Logger.getLogger(PaymentEventsConsumer.class);

    private final PaymentService paymentService;
    private final OrderPaymentResultService orderPaymentResultService;
    private final ObjectMapper objectMapper;

    @Inject
    public PaymentEventsConsumer(PaymentService paymentService,
                                 OrderPaymentResultService orderPaymentResultService,
                                 ObjectMapper objectMapper) {
        this.paymentService = paymentService;
        this.orderPaymentResultService = orderPaymentResultService;
        this.objectMapper = objectMapper;
    }

    @Incoming("payment-events-in")
    @Blocking
    @Retry(maxRetries = 3, delay = 300)
    public void onPaymentEvent(String payload) {
        JsonNode node;
        try {
            node = objectMapper.readTree(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Payload de evento de pagamento inválido: " + e.getOriginalMessage(), e);
        }
        String eventType = node.path("eventType").asText("");
        try {
            switch (eventType) {
                case PaymentRequestedEvent.EVENT_TYPE ->
                        paymentService.handleRequested(objectMapper.treeToValue(node, PaymentRequestedEvent.class));
                case PaymentResultEvent.APPROVED_EVENT, PaymentResultEvent.DECLINED_EVENT ->
                        orderPaymentResultService.handle(objectMapper.treeToValue(node, PaymentResultEvent.class));
                case PaymentCancelRequestedEvent.EVENT_TYPE -> {
                    PaymentCancelRequestedEvent event = objectMapper.treeToValue(node, PaymentCancelRequestedEvent.class);
                    paymentService.cancelPendingForOrder(event.orderId(), event.reason());
                }
                default -> throw new IllegalArgumentException("Tipo de evento de pagamento desconhecido: " + eventType);
            }
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Evento de pagamento inválido tipo=" + eventType, e);
        }
        LOG.debugf("Evento de pagamento processado tipo=%s", eventType);
    }
}
