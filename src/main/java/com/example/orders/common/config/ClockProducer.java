package com.example.orders.common.config;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;

import java.time.Clock;

/**
 * Disponibiliza um {@link Clock} UTC injetável em vez de chamadas estáticas a
 * {@code Instant.now()}, facilitando testes e raciocínio sobre tempo.
 */
@ApplicationScoped
public class ClockProducer {


    @Produces
    @ApplicationScoped
    public Clock clock() {
        return Clock.systemUTC();
    }
}
