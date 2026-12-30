package com.example.orders.order;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/** Agendador da expiração de reservas/pedidos não pagos. */
@ApplicationScoped
public class OrderExpiryJob {

    private static final Logger LOG = Logger.getLogger(OrderExpiryJob.class);
    private static final int BATCH_SIZE = 50;

    private final OrderExpiryService expiryService;

    @Inject
    public OrderExpiryJob(OrderExpiryService expiryService) {
        this.expiryService = expiryService;
    }

    @Scheduled(every = "${app.payment.reservation-sweep-interval}", delayed = "${app.payment.reservation-sweep-interval}",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void sweep() {
        try {
            int expired = expiryService.expireOverdue(BATCH_SIZE);
            if (expired > 0) {
                LOG.infof("Expiração: %d pedido(s) expirado(s) por falta de pagamento", expired);
            }
        } catch (RuntimeException e) {
            LOG.errorf(e, "Expiração: erro inesperado no ciclo de varredura");
        }
    }
}
