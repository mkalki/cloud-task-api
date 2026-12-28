package com.mkalki.cloudtaskapi.metrics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The committed Grafana dashboard and Prometheus config: valid, and they use the metric names the code exposes. */
class MonitoringConfigFilesTest {

    private static final Path JOBS_DASHBOARD = Path.of("grafana/dashboards/cloudtask-jobs-dashboard.json");
    private static final Path V1_DASHBOARD = Path.of("grafana/dashboards/cloudtask-dashboard.json");

    private static List<String> expressions(JsonNode dashboard) {
        List<String> exprs = new ArrayList<>();
        dashboard.path("panels").forEach(panel -> panel.path("targets")
                .forEach(target -> exprs.add(target.path("expr").asText())));
        return exprs;
    }

    @Test
    void theJobsDashboardIsValidJsonAndQueriesEveryF7Metric() throws Exception {
        JsonNode dashboard = new ObjectMapper().readTree(Files.readString(JOBS_DASHBOARD));
        String all = String.join("\n", expressions(dashboard));

        assertThat(dashboard.path("uid").asText()).isEqualTo("cloudtask-jobs");
        assertThat(all).contains(
                "jobs_queue_depth", "jobs_dead", "jobs_executed_total", "jobs_attempt_duration_seconds_bucket",
                "jobs_retries_total", "jobs_lease_expired_total", "jobs_schedule_lag_seconds_bucket",
                "workers_active", "up{job=\"cloudtask-worker\"}");
        dashboard.path("panels").forEach(panel -> assertThat(panel.path("datasource").path("uid").asText())
                .as(panel.path("title").asText()).isEqualTo("prometheus"));
    }

    @Test
    void theV1DashboardIsStillThere() throws Exception {
        JsonNode dashboard = new ObjectMapper().readTree(Files.readString(V1_DASHBOARD));

        assertThat(dashboard.path("spec").path("elements").size()).isEqualTo(8);
    }

    @Test
    void prometheusKeepsTheAppJobAndDiscoversEveryWorkerReplica() throws Exception {
        String config = Files.readString(Path.of("prometheus.yml"));

        assertThat(config).contains("job_name: \"cloudtask\"", "\"app:8081\"");
        assertThat(config).contains("job_name: \"cloudtask-worker\"", "dns_sd_configs:", "\"worker\"", "port: 8081");
    }
}
