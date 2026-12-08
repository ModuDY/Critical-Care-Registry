package com.ccr.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;
import java.util.Set;

/** Approved read-only endpoints keyed by the data source code in the administration page. */
@ConfigurationProperties("etl.gateway")
public record GatewayProperties(String observationChannel, Map<String, Source> sources) {
    public GatewayProperties {
        sources = sources == null ? Map.of() : Map.copyOf(sources);
    }

    public record Source(String url, String username, String password, String schema, Set<String> tables) {
        public Source { tables = tables == null ? Set.of() : Set.copyOf(tables); }
        @Override
        public String toString() { return "Gateway source connection"; }
    }
}
