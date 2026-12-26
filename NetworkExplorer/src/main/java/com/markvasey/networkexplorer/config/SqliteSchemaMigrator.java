package com.markvasey.networkexplorer.config;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Ensures additive SQLite column migrations apply cleanly to existing databases
 * without losing device history, governance settings, or baselines.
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
        if (!deviceCols.contains("router_name")) {
            jdbc.sql("ALTER TABLE devices ADD COLUMN router_name TEXT").update();
        }
        if (!deviceCols.contains("connection_info")) {
            jdbc.sql("ALTER TABLE devices ADD COLUMN connection_info TEXT").update();
        }
        if (!deviceCols.contains("device_type_hint")) {
            jdbc.sql("ALTER TABLE devices ADD COLUMN device_type_hint TEXT").update();
        }

        List<String> findingCols = jdbc.sql("PRAGMA table_info(security_findings)")
                .query((rs, rowNum) -> rs.getString("name"))
                .list();

        if (!findingCols.contains("ack_comment")) {
            jdbc.sql("ALTER TABLE security_findings ADD COLUMN ack_comment TEXT").update();
        }
        if (!findingCols.contains("acknowledged_at")) {
            jdbc.sql("ALTER TABLE security_findings ADD COLUMN acknowledged_at TEXT").update();
        }
    }
}
