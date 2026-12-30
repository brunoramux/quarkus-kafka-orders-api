package com.example.orders.outbox;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.time.Duration;

/**
 * Parâmetros do publicador do Outbox.
 * {@code pollInterval} e {@code initialDelay} também são referenciados pela
 * anotação {@code @Scheduled} via expressões de configuração.
 */
@ConfigMapping(prefix = "app.outbox")
public interface OutboxConfig {

    /** Intervalo entre ciclos do publicador (mínimo de 1s no scheduler simples). */
    @WithDefault("1s")
    Duration pollInterval();

    /** Atraso antes do primeiro ciclo do publicador. */
    @WithDefault("1s")
    Duration initialDelay();

    /** Permite desligar o agendador em cenários controlados (ex.: testes específicos). */
    @WithDefault("true")
    boolean publisherEnabled();

    /** Máximo de eventos reivindicados por ciclo. */
    @WithDefault("20")
    int batchSize();

    /** Tempo de posse de um evento em PROCESSING antes de poder ser retomado. */
    @WithDefault("30s")
    Duration lease();

    /** Backoff base para a primeira falha de publicação. */
    @WithDefault("1s")
    Duration baseBackoff();

    /** Teto do backoff exponencial. */
    @WithDefault("60s")
    Duration maxBackoff();

    /** Tempo máximo de espera pela confirmação (ack) do Kafka para cada evento. */
    @WithDefault("10s")
    Duration sendTimeout();
}
