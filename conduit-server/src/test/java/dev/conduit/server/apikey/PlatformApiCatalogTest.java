package dev.conduit.server.apikey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.security.SecureRandom;

import static org.assertj.core.api.Assertions.assertThat;

/** 平台密钥登记表：按方法 + 路径精确匹配；两类密钥文本互不解析。全部平台接口的归类在 {@link PlatformApiKeyIT}。 */
class PlatformApiCatalogTest {

    @ParameterizedTest
    @CsvSource({"GET,/api/v1/platform/overview", "HEAD,/api/v1/platform/overview", "GET,/api/v1/platform/tenants",
            "POST,/api/v1/platform/tenants", "PUT,/api/v1/platform/tenants/abc", "GET,/api/v1/platform/rules-runtime",
            "POST,/api/v1/platform/bus/layout", "GET,/api/v1/platform/telemetry/replay",
            "POST,/api/v1/platform/telemetry/replay", "DELETE,/api/v1/platform/telemetry/replay"})
    void open(String method, String path) {
        assertThat(PlatformApiCatalog.allows(method, path)).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"DELETE,/api/v1/platform/tenants/abc", "POST,/api/v1/platform/tenants/abc/disable",
            "POST,/api/v1/platform/tenants/abc/enable", "POST,/api/v1/platform/tenants/abc/enter",
            "GET,/api/v1/platform/tenants/abc/users", "POST,/api/v1/platform/tenants/abc/users/u/reset-password",
            "PUT,/api/v1/platform/tenants/abc/disable", "GET,/api/v1/platform/rules-runtime/devices/d/counter",
            "GET,/api/v1/platform/api-keys", "POST,/api/v1/platform/api-keys", "POST,/api/v1/platform/api-keys/1/revoke",
            "GET,/api/v1/platform/overview/", "PUT,/api/v1/platform/tenants/", "PATCH,/api/v1/platform/tenants/abc",
            "OPTIONS,/api/v1/platform/overview", "GET,/api/v1/platform/overviewx", "GET,/x/api/v1/platform/overview",
            "GET,/api/v1/devices", "GET,/api/v1/me", "POST,/api/v1/auth/exit-tenant"})
    void closed(String method, String path) {
        assertThat(PlatformApiCatalog.allows(method, path)).isFalse();
    }

    @Test
    void nullsAreClosed() {
        assertThat(PlatformApiCatalog.allows(null, "/api/v1/platform/overview")).isFalse();
        assertThat(PlatformApiCatalog.allows("GET", null)).isFalse();
    }

    @Test
    void tokenKindsDoNotParseAsEachOther() {
        ApiKeyTokens.Generated platform = ApiKeyTokens.generatePlatform(new SecureRandom());
        ApiKeyTokens.Generated tenant = ApiKeyTokens.generate(new SecureRandom());
        assertThat(platform.token()).startsWith("cdp_");
        assertThat(ApiKeyTokens.parsePlatform(platform.token())).get().extracting(ApiKeyTokens.Parsed::keyId)
                .isEqualTo(platform.keyId());
        assertThat(ApiKeyTokens.parse(platform.token())).isEmpty();
        assertThat(ApiKeyTokens.parsePlatform(tenant.token())).isEmpty();
    }
}
