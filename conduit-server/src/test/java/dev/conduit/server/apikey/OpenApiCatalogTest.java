package dev.conduit.server.apikey;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 开放接口清单（V0.7-A spec 第 6 节）：21 个前缀的精确与子路径匹配、清单外路径与项目成员排除、路径模板同样适用。 */
class OpenApiCatalogTest {

    @Test
    void prefixesInSpecOrder() {
        assertThat(OpenApiCatalog.PREFIXES).containsExactly("products", "codecs", "devices", "device-imports",
                "device-stats", "device-exports", "telemetry", "alarms", "alarm-rules", "batch-jobs", "organization",
                "customers", "projects", "sites", "assets", "dashboards", "report-schedules", "report-runs", "overview",
                "config-export", "config-import");
    }

    @Test
    void everyPrefixAndSubPathAllowed() {
        for (String prefix : OpenApiCatalog.PREFIXES) {
            assertThat(OpenApiCatalog.allows("/api/v1/" + prefix)).as(prefix).isTrue();
            assertThat(OpenApiCatalog.allows("/api/v1/" + prefix + "/x")).as(prefix + "/x").isTrue();
        }
    }

    @Test
    void closedPathsRejected() {
        for (String path : List.of("/api/v1/devicesX", "/api/v1/users", "/api/v1/me/api-keys", "/api/v1/api-keys",
                "/api/v1/platform/overview", "/api/v1/roles", "/api/v1/authorization/me", "/api/v1/invitations",
                "/api/v1/ota/download/u-1", "/api/v1/auth/me", "/api/v1/openapi.json", "/api/v1/", "/api/v1",
                "/actuator/prometheus", "/api/v2/devices", "", "/api/v1/devices-x/1")) {
            assertThat(OpenApiCatalog.allows(path)).as(path).isFalse();
        }
        assertThat(OpenApiCatalog.allows(null)).isFalse();
    }

    @Test
    void projectMembersExcluded() {
        assertThat(OpenApiCatalog.allows("/api/v1/projects/p1/members")).isFalse();
        assertThat(OpenApiCatalog.allows("/api/v1/projects/p1/members/")).isFalse();
        assertThat(OpenApiCatalog.allows("/api/v1/projects/{code}/members/{username}")).isFalse();
        assertThat(OpenApiCatalog.allows("/api/v1/projects/p1")).isTrue();
        assertThat(OpenApiCatalog.allows("/api/v1/projects/{code}")).isTrue();
        assertThat(OpenApiCatalog.allows("/api/v1/projects/p1/members-summary")).isTrue();
    }

    @Test
    void docPath() {
        assertThat(OpenApiCatalog.DOC_PATH).isEqualTo("/api/v1/openapi.json");
    }
}
