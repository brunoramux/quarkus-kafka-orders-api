package com.example.orders.order.messaging;

import com.example.orders.order.OrderSettlementService;
import com.example.orders.order.SettlementOutcome;
import com.example.orders.order.event.OrderCreatedEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.smallrye.reactive.messaging.annotations.Blocking;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.faulttolerance.Retry;
import org.eclipse.microprofile.reactive.messaging.Incoming;
import org.jboss.logging.Logger;

/**
 * Consumidor de {@code order-events} (canal {@code order-events-in}).
 *
 * <p>Falhas de processamento (payload inválido, banco indisponível, erro
 * inesperado) são repetidas até 3 vezes, com 300 ms de intervalo. Esgotadas as
 * tentativas, a configuração {@code failure-strategy=dead-letter-queue} publica
 * o registro em {@code order-events-dlq} e confirma o offset.
 *
 * <p>O método não abre transação: quem abre é {@link OrderSettlementService},
 * garantindo que CADA tentativa tenha uma transação nova. Isso também evita
 * manter uma transação aberta durante o intervalo entre tentativas.
 */
@ApplicationScoped
public class OrderEventsConsumer {

    private static final Logger LOG = Logger.getLogger(OrderEventsConsumer.class);

    private final OrderSettlementService settlementService;
    private final ObjectMapper objectMapper;

    @Inject
    public OrderEventsConsumer(OrderSettlementService settlementService, ObjectMapper objectMapper) {
        this.settlementService = settlementService;
        this.objectMapper = objectMapper;
    }

    @Incoming("order-events-in")
    @Blocking
    @Retry(maxRetries = 3, delay = 300)
    public void onOrderEvent(String payload) {
        OrderCreatedEvent event = parse(payload);
        SettlementOutcome outcome = settlementService.handle(event);
        LOG.debugf("Evento order.created processado eventId=%s pedidoId=%s resultado=%s",
                event.eventId(), event.orderId(), outcome);
    }

    private OrderCreatedEvent parse(String payload) {
        OrderCreatedEvent event;
        try {
            event = objectMapper.readValue(payload, OrderCreatedEvent.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Payload de order.created inválido: " + e.getOriginalMessage(), e);
        }
        if (event.eventId() == null || event.orderId() == null) {
            throw new IllegalArgumentException("Evento order.created sem eventId ou orderId");
        }
        return event;
    }
}
