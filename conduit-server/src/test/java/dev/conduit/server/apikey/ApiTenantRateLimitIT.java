package dev.conduit.server.apikey;

import dev.conduit.server.auth.Roles;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 同一租户全部密钥合计限流（V0.7-A spec 第 7 节）：tenant-rate-limit=3 时两把限 20 的密钥同一秒第 4 次即 429。 */
@SpringBootTest(properties = "conduit.api.tenant-rate-limit=3")
class ApiTenantRateLimitIT extends ApiRateLimitTestSupport {

    @Test
    void tenantLimit() throws Exception {
        long tenant = createTenant("akt-");
        String jwt = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        Key first = createKey(jwt, "FULL", 3);
        Key second = createKey(jwt, "FULL", 3);
        // 创建接口不许超过租户上限，直接改库得到高于租户上限的密钥
        jdbc.update("update api_key set rate_limit = 20 where tenant_id = ?", tenant);

        List<MockHttpServletResponse> responses = burst(4, first, second).responses();
        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactly(200, 200, 200, 429);
        MockHttpServletResponse rejected = responses.get(3);
        assertThat(rejected.getHeader("Retry-After")).isEqualTo("1");
        assertThat(rejected.getHeader("X-RateLimit-Limit")).isEqualTo("20");
        assertThat(rejected.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
    }
}
