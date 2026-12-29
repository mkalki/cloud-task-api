package com.mkalki.cloudtaskapi.config;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F10: the production invariants of compose.prod.yaml and the CD workflow, read as text. The files use Compose tags
 * such as "!reset", which a plain YAML parser rejects, so the checks are on lines. A change that breaks one of these
 * fails the build before it can deploy.
 */
class DeployConfigFilesTest {

    private static String read(String path) throws Exception {
        return Files.readString(Path.of(path)).replace("\r\n", "\n");
    }

    /** The text of one top-level service block in a Compose file, from "  name:" up to the next service. */
    private static String service(String compose, String name) {
        Matcher m = Pattern.compile("(?ms)^  " + name + ":\\n(.*?)(?=^  [a-z]+:\\n|\\z)").matcher(compose);
        assertThat(m.find()).as("service " + name).isTrue();
        return m.group(1);
    }

    @Test
    void postgresAndPrometheusPublishNoPortInProduction() throws Exception {
        String prod = read("compose.prod.yaml");

        assertThat(service(prod, "postgres")).contains("ports: !reset []");
        assertThat(service(prod, "prometheus")).contains("ports: !reset []");
        // Redis and the workers have no "ports:" in the base file, and the override must not add one.
        assertThat(service(prod, "redis")).doesNotContain("ports:");
        assertThat(service(prod, "worker")).doesNotContain("ports:");
    }

    /** Nginx on the host is the only way in. A port without "127.0.0.1:" would listen on every interface. */
    @Test
    void theAppListensOnLoopbackOnlyInProductionSoNginxCannotBeBypassed() throws Exception {
        String app = service(read("compose.prod.yaml"), "app");

        assertThat(app).contains("ports: !override", "\"127.0.0.1:8080:8080\"", "\"127.0.0.1:8081:8081\"");
        assertThat(app).doesNotContain("\"8080:8080\"");
    }

    @Test
    void everyProductionServiceHasAMemoryLimitAndEveryJvmAHeapBelowIt() throws Exception {
        String prod = read("compose.prod.yaml");

        for (String name : new String[]{"postgres", "redis", "app", "worker", "prometheus", "grafana"}) {
            assertThat(service(prod, name)).as(name).containsPattern("mem_limit: \\d+m");
        }
        assertThat(service(prod, "app")).contains("-Xmx384m", "mem_limit: 640m");
        assertThat(service(prod, "worker")).contains("-Xmx256m", "mem_limit: 448m");
    }

    @Test
    void grafanaNeedsAPasswordInProductionAndRedisNeverEvictsQueueEntries() throws Exception {
        String prod = read("compose.prod.yaml");

        assertThat(service(prod, "grafana")).contains("${GRAFANA_ADMIN_PASSWORD:?");
        assertThat(service(prod, "redis")).contains("\"--maxmemory-policy\", \"noeviction\"");
    }

    @Test
    void theDeployUsesTheProductionFileAndChecksRedisAndALiveWorker() throws Exception {
        String cd = read(".github/workflows/cd.yml");

        assertThat(cd).contains("export COMPOSE_FILE=compose.yaml:compose.prod.yaml");
        assertThat(cd).contains("(\"db\", \"redis\")");
        assertThat(cd).contains("http://localhost:8080/api/v1/admin/workers");
        assertThat(cd).contains("secrets.CD_ADMIN_USERNAME", "secrets.CD_ADMIN_PASSWORD");
        assertThat(cd).contains("if: failure()");
        // The old fixed --scale would override WORKER_REPLICAS.
        assertThat(cd).doesNotContain("--scale worker");
    }
}
