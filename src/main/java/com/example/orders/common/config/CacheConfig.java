package com.example.orders.common.config;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.time.Duration;

@ConfigMapping(prefix = "app.cache")
public interface CacheConfig {

    /**
     * TTL das entradas do catálogo no Redis. Ex.: {@code 5m}, {@code 30s}.
     */
    @WithDefault("5m")
    Duration productTtl();
}
