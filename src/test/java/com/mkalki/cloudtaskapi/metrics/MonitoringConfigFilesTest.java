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

    /**
     * A percentile is only correct across workers when the bucket counts are added first: histogram_quantile over
     * sum by (le). Averaging per-worker percentiles gives a number that is not a percentile of anything.
     */
    @Test
    void everyPercentileAddsTheBucketsOfAllProcessesFirst() throws Exception {
        JsonNode dashboard = new ObjectMapper().readTree(Files.readString(JOBS_DASHBOARD));
        List<String> quantiles = expressions(dashboard).stream().filter(e -> e.contains("histogram_quantile")).toList();

        assertThat(quantiles).isNotEmpty();
        for (String expr : quantiles) {
            assertThat(expr).as(expr)
                    .containsPattern("histogram_quantile\\(0\\.\\d+, sum by \\(le(, \\w+)*\\) \\(rate\\(\\w+_bucket\\[")
                    .doesNotContain("avg");
        }
    }

    @Test
    void theV1DashboardIsStillThere() throws Exception {
        JsonNode dashboard = new ObjectMapper().readTree(Files.readString(V1_DASHBOARD));

        assertThat(dashboard.path("spec").path("elements").size()).isEqualTo(8);
    }

    /** Prometheus has no login and Grafana's default login is admin/admin: neither may listen on every interface. */
    @Test
    void prometheusAndGrafanaArePublishedOnLoopbackOnlyAndGrafanaHasNoOpenDoor() throws Exception {
        String compose = Files.readString(Path.of("compose.yaml"));

        assertThat(compose).contains("\"127.0.0.1:9090:9090\"", "\"127.0.0.1:3000:3000\"");
        assertThat(compose).doesNotContain("\"9090:9090\"", "\"3000:3000\"");
        assertThat(compose).contains(
                "GF_SECURITY_ADMIN_PASSWORD: ${GRAFANA_ADMIN_PASSWORD",
                "GF_AUTH_ANONYMOUS_ENABLED: \"false\"",
                "GF_USERS_ALLOW_SIGN_UP: \"false\"");
    }

    /** They read their mounted config only at start, and "compose up" does not recreate them when a file changes. */
    @Test
    void everyDeployRestartsPrometheusAndGrafanaAfterTheStackIsUp() throws Exception {
        String cd = Files.readString(Path.of(".github/workflows/cd.yml"));

        int up = cd.indexOf("docker compose up -d --no-build");
        int restart = cd.indexOf("docker compose restart prometheus grafana");
        assertThat(up).isPositive();
        assertThat(restart).isGreaterThan(up);
    }

    @Test
    void prometheusKeepsTheAppJobAndDiscoversEveryWorkerReplica() throws Exception {
        String config = Files.readString(Path.of("prometheus.yml"));

        assertThat(config).contains("job_name: \"cloudtask\"", "\"app:8081\"");
        assertThat(config).contains("job_name: \"cloudtask-worker\"", "dns_sd_configs:", "\"worker\"", "port: 8081");
    }
}
