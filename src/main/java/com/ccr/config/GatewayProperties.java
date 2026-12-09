package com.ccr.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Map;
import java.util.Set;

/** Approved read-only endpoints keyed by the data source code in the administration page. */
@ConfigurationProperties("etl.gateway")
public record GatewayProperties(String observationChannel, Map<String, Source> sources,
                                @DefaultValue("20000") int batchRows) {
    public GatewayProperties {
        sources = sources == null ? Map.of() : Map.copyOf(sources);
        if (batchRows < 1 || batchRows > 100_000) {
            throw new IllegalArgumentException("etl.gateway.batch-rows 须在 1 至 100000 之间");
        }
    }

    public record Source(String url, String username, String password, String schema, Set<String> tables) {
        public Source { tables = tables == null ? Set.of() : Set.copyOf(tables); }
        @Override
        public String toString() { return "Gateway source connection"; }
    }
}
