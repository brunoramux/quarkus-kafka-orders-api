package com.example.orders.notification;

import io.quarkus.mailer.Mail;
import io.quarkus.mailer.Mailer;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Drena a fila {@code email_outbox} enviando e-mails via Quarkus Mailer.
 * Falhas são retentadas com backoff exponencial até {@code email-max-attempts};
 * depois disso o e-mail vira FAILED (visível para operação).
 */
@ApplicationScoped
public class EmailOutboxDispatcher {

    private static final Logger LOG = Logger.getLogger(EmailOutboxDispatcher.class);
    private static final int BATCH_SIZE = 20;

    private final EmailOutboxRepository repository;
    private final Mailer mailer;
    private final Clock clock;
    private final int maxAttempts;
    private final Duration baseBackoff;
    private final Duration maxBackoff;
    private volatile boolean stopping;

    @Inject
    public EmailOutboxDispatcher(EmailOutboxRepository repository,
                                 Mailer mailer,
                                 Clock clock,
                                 @ConfigProperty(name = "app.notification.email-max-attempts") int maxAttempts,
                                 @ConfigProperty(name = "app.notification.email-base-backoff") Duration baseBackoff,
                                 @ConfigProperty(name = "app.notification.email-max-backoff") Duration maxBackoff) {
        this.repository = repository;
        this.mailer = mailer;
        this.clock = clock;
        this.maxAttempts = maxAttempts;
        this.baseBackoff = baseBackoff;
        this.maxBackoff = maxBackoff;
    }

    void onShutdown(@Observes ShutdownEvent event) {
        this.stopping = true;
    }

    @Scheduled(every = "${app.notification.email-poll-interval}", delayed = "${app.notification.email-initial-delay}",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void scheduledDispatch() {
        if (stopping) {
            return;
        }
        try {
            int sent = dispatchPending();
            if (sent > 0) {
                LOG.infof("Notificações: %d e-mail(s) enviado(s)", sent);
            }
        } catch (RuntimeException e) {
            if (stopping || isShutdownRelated(e)) {
                LOG.debug("Notificações: ciclo interrompido pelo desligamento da aplicação");
            } else {
                LOG.errorf(e, "Notificações: erro inesperado no ciclo de envio");
            }
        }
    }

    private static boolean isShutdownRelated(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && (message.contains("EntityManagerFactory is closed")
                    || message.contains("Unable to find an EntityManagerFactory")
                    || message.contains("Error Occurred After Shutdown"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** Executa um ciclo; exposto para testes. */
    public int dispatchPending() {
        if (stopping) {
            return 0;
        }
        Instant now = clock.instant();
        int sent = 0;
        for (EmailOutboxRepository.PendingEmail email : repository.findPending(now, BATCH_SIZE)) {
            try {
                mailer.send(Mail.withText(email.to(), email.subject(), email.body()));
                repository.markSent(email.id(), clock.instant());
                sent++;
            } catch (RuntimeException e) {
                int attemptsAfter = email.attempts() + 1;
                boolean definitive = attemptsAfter >= maxAttempts;
                Duration delay = backoff(email.attempts());
                repository.markFailed(email.id(), describe(e), clock.instant().plus(delay), definitive);
                LOG.warnf("Notificações: falha ao enviar e-mail id=%s tentativa=%d definitiva=%s: %s",
                        email.id(), attemptsAfter, definitive, describe(e));
            }
        }
        return sent;
    }

    private Duration backoff(int attempts) {
        int exponent = Math.min(Math.max(attempts, 0), 20);
        Duration delay;
        try {
            delay = baseBackoff.multipliedBy(1L << exponent);
        } catch (ArithmeticException e) {
            return maxBackoff;
        }
        return delay.compareTo(maxBackoff) > 0 ? maxBackoff : delay;
    }

    private static String describe(Throwable e) {
        return e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName()
                : e.getClass().getSimpleName() + ": " + e.getMessage();
    }
}
