package dev.conduit.server.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.auth.Roles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 推送管理接口（V0.7-B spec 第 6、7 节）：校验、密钥只出现一次、凭据不外泄、测试、重发、上限、范围占用、权限。 */
@ExtendWith(OutputCaptureExtension.class)
class WebhookApiIT extends WebhookTestBase {

    private String body(String name, String url, String extra) {
        return "{\"name\":\"%s\",\"url\":\"%s\",\"onAlarm\":true%s}".formatted(name, url, extra);
    }

    @Test
    void secretsNeverComeBack(CapturedOutput output) throws Exception {
        JsonNode created = create("/s?token=url-token-1", ",\"authorization\":\"Bearer super-secret-1\"");
        String secret = created.path("secret").asText();
        long id = created.path("webhook").path("id").asLong();
        assertThat(secret).startsWith("whsec_");
        assertThat(created.path("webhook").path("health").asText()).isEqualTo("UNUSED");
        assertThat(created.path("webhook").path("hasAuthorization").asBoolean()).isTrue();
        ok(call(admin, HttpMethod.POST, "/" + id + "/test", null));
        String all = call(admin, HttpMethod.GET, "", null).getContentAsString(StandardCharsets.UTF_8)
                + call(admin, HttpMethod.GET, "/" + id + "/deliveries", null).getContentAsString(StandardCharsets.UTF_8);
        assertThat(all).doesNotContain(secret, "super-secret-1");
        assertThat(jdbc.queryForObject("select secret_enc || authorization_enc from webhook where id = ?", String.class, id))
                .doesNotContain(secret, "super-secret-1");
        assertThat(output.getAll()).contains("Webhook created: id=" + id).doesNotContain(secret, "super-secret-1", "url-token-1");
    }

    @Test
    void validation() throws Exception {
        String u = url("/v");
        expect(call(admin, HttpMethod.POST, "", body(" ", u, "")), 400, "INVALID_REQUEST");
        expect(call(admin, HttpMethod.POST, "", "{\"name\":\"a\",\"url\":\"" + u + "\"}"), 400, "INVALID_REQUEST");
        expect(call(admin, HttpMethod.POST, "", body("a", u, ",\"severity\":[]")), 400, "UNKNOWN_FIELD");
        expect(call(admin, HttpMethod.POST, "", body("a", u, ",\"severities\":[\"HIGH\"]")), 400, "INVALID_REQUEST");
        expect(call(admin, HttpMethod.POST, "", body("a", u, ",\"authorization\":\"a\\r\\nX: 1\"")), 400, "INVALID_REQUEST");
        expect(call(admin, HttpMethod.POST, "", body("a", u, ",\"scope\":{\"siteCode\":\"nope\"}")), 404, "SCOPE_NOT_FOUND");
        for (String bad : new String[]{"ftp://a.com/", "/x", "https://", "https://u:p@a.com/", "https://a.com/#f", "not a url"}) {
            expect(call(admin, HttpMethod.POST, "", body("a", bad, "")), 400, "WEBHOOK_URL_INVALID");
        }
        for (String blocked : new String[]{"http://10.0.0.1/", "https://192.168.1.1/", "https://169.254.169.254/latest",
                "http://8.8.8.8/", "https://[fd00::1]/"}) {
            expect(call(admin, HttpMethod.POST, "", body("a", blocked, "")), 400, "WEBHOOK_URL_BLOCKED");
        }
        expect(call(admin, HttpMethod.POST, "", body("a", "https://no-such-host.invalid/", "")), 400, "WEBHOOK_URL_UNRESOLVED");
        ok(call(admin, HttpMethod.POST, "", body("同名", u, "")));
        expect(call(admin, HttpMethod.POST, "", body("同名", u, "")), 409, "WEBHOOK_NAME_EXISTS");
        for (int i = 0; i < 9; i++) {
            createId("/n", "");
        }
        expect(call(admin, HttpMethod.POST, "", body("第十一个", u, "")), 409, "TOO_MANY_WEBHOOKS");
    }

    /** 修改带版本；换主机必须重填或清除 Authorization，否则可以把别人的凭据骗到自己的服务器。 */
    @Test
    void updateProtectsStoredCredential() throws Exception {
        long id = createId("/u", ",\"authorization\":\"Bearer keep\"");
        String scope = ",\"scope\":{\"type\":\"TENANT\"},\"expectedVersion\":1";
        expect(call(admin, HttpMethod.PUT, "/" + id, body("改名", url("/u2"), ",\"expectedVersion\":1")), 400, "INVALID_REQUEST");
        expect(call(admin, HttpMethod.PUT, "/" + id, body("改名", url("/u2").replace("127.0.0.1", "127.0.0.2"), scope)),
                400, "WEBHOOK_AUTHORIZATION_REQUIRED");
        JsonNode same = ok(call(admin, HttpMethod.PUT, "/" + id, body("改名", url("/u2"), scope)));
        assertThat(same.path("hasAuthorization").asBoolean()).isTrue();
        assertThat(same.path("version").asInt()).isEqualTo(2);
        expect(call(admin, HttpMethod.PUT, "/" + id, body("改名", url("/u2"), scope)), 409, "WEBHOOK_VERSION_CONFLICT");
        JsonNode cleared = ok(call(admin, HttpMethod.PUT, "/" + id, body("改名", url("/u2").replace("127.0.0.1", "127.0.0.2"),
                scope.replace(":1", ":2") + ",\"authorization\":\"\"")));
        assertThat(cleared.path("hasAuthorization").asBoolean()).isFalse();
    }

    @Test
    void testRotateAndResend() throws Exception {
        JsonNode created = create("/t", "");
        long id = created.path("webhook").path("id").asLong();
        JsonNode result = ok(call(admin, HttpMethod.POST, "/" + id + "/test", null));
        assertThat(result.path("ok").asBoolean()).isTrue();
        assertThat(received.getFirst().event()).isEqualTo("test");
        assertThat(received.getFirst().json().has("alarm")).isFalse();
        expect(call(admin, HttpMethod.POST, "/" + id + "/test", null), 429, "WEBHOOK_TEST_TOO_FREQUENT");

        // 换密钥：24 小时内新旧两个签名都在，之后只剩新的
        String fresh = ok(call(admin, HttpMethod.POST, "/" + id + "/rotate-secret", null)).path("secret").asText();
        opened();
        dispatcher.runOnce();
        Received both = received.getLast();
        long ts = Long.parseLong(both.headers().get("X-conduit-timestamp"));
        assertThat(both.headers().get("X-conduit-signature")).isEqualTo(
                WebhookCrypto.signature(fresh, created.path("secret").asText(), ts, both.body()));
        clock.advance(java.time.Duration.ofHours(25));
        opened();
        dispatcher.runOnce();
        assertThat(received.getLast().headers().get("X-conduit-signature")).doesNotContain(",");

        // 重新发送：编号与正文不变
        respond = r -> 500;
        opened();
        dispatcher.runOnce();
        long last = ((Number) rows(id).getLast().get("id")).longValue();
        expect(call(admin, HttpMethod.POST, "/" + id + "/deliveries/" + last + "/resend", null), 409, "WEBHOOK_DELIVERY_STATE");
        jdbc.update("update webhook_delivery set status = 'FAILED', error = 'EXPIRED' where id = ?", last);
        assertThat(view(id).path("failed").asLong()).isEqualTo(1);
        assertThat(ok(call(admin, HttpMethod.POST, "/" + id + "/deliveries/resend-failed", null)).path("count").asInt()).isEqualTo(1);
        respond = r -> 200;
        dispatcher.runOnce();
        assertThat(received.getLast().body()).isEqualTo(received.get(received.size() - 2).body());
        JsonNode detail = ok(call(admin, HttpMethod.GET, "/" + id + "/deliveries/" + last, null));
        assertThat(detail.path("body").asText()).isEqualTo(received.getLast().body());
        assertThat(detail.path("delivery").path("subject").asText()).isEqualTo(device.deviceKey());
        JsonNode page = ok(call(admin, HttpMethod.GET, "/" + id + "/deliveries?status=SENT&size=2", null));
        assertThat(page.path("items")).hasSize(2);
        assertThat(page.path("total").asInt()).isEqualTo(4);
        expect(call(admin, HttpMethod.GET, "/" + id + "/deliveries?status=X", null), 400, "INVALID_REQUEST");
    }

    /** 只读成员、API 密钥、别的租户都不行；进入租户的平台管理员可以；被引用的站点不能删。 */
    @Test
    void accessAndScopeInUse() throws Exception {
        String site = unique("s");
        jdbc.update("insert into site (tenant_id, project_id, code, name) select ?, id, ?, '站点乙' from project where tenant_id = ?",
                tenant, site, tenant);
        long id = createId("/a", ",\"scope\":{\"siteCode\":\"" + site + "\"}");
        String viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        expect(call(viewer, HttpMethod.GET, "", null), 403, "FORBIDDEN");
        expect(call(viewer, HttpMethod.POST, "/" + id + "/test", null), 403, "FORBIDDEN");
        String other = bearer(login(createUser(createTenant("who-"), Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        expect(call(other, HttpMethod.GET, "/" + id, null), 404, "NOT_FOUND");
        assertThat(ok(call(other, HttpMethod.GET, "", null))).isEmpty();

        String key = json.readTree(mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"k\",\"access\":\"FULL\"}")).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8)).path("token").asText();
        expect(call(bearer(key), HttpMethod.GET, "", null), 403, "API_KEY_PATH_NOT_ALLOWED");

        String entered = json.readTree(mvc.perform(post("/api/v1/platform/tenants/" + tenantCode(tenant) + "/enter")
                .header(HttpHeaders.AUTHORIZATION, bearer(loginAsPlatformAdmin()))).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8)).path("accessToken").asText();
        assertThat(ok(call(bearer(entered), HttpMethod.GET, "", null))).hasSize(1);

        var used = mvc.perform(delete("/api/v1/sites/" + site).header(HttpHeaders.AUTHORIZATION, admin)).andReturn().getResponse();
        expect(used, 409, "SCOPE_IN_USE");
        assertThat(call(admin, HttpMethod.DELETE, "/" + id, null).getStatus()).isEqualTo(204);
        expect(call(admin, HttpMethod.GET, "/" + id, null), 404, "NOT_FOUND");
    }
}
