package com.markvasey.networkexplorer.config;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Ensures additive SQLite column migrations apply cleanly to existing Phase 1 databases
 * without losing device history or baselines.
 */
@Component
public class SqliteSchemaMigrator {

    private final JdbcClient jdbc;

    public SqliteSchemaMigrator(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    public void migrate() {
        List<String> deviceCols = jdbc.sql("PRAGMA table_info(devices)")
                .query((rs, rowNum) -> rs.getString("name"))
                .list();

        if (!deviceCols.contains("nuclei_opt_in")) {
            jdbc.sql("ALTER TABLE devices ADD COLUMN nuclei_opt_in INTEGER NOT NULL DEFAULT 0").update();
        }
    }
}
