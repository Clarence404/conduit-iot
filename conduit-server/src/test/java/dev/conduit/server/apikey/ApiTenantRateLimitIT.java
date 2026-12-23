package dev.conduit.server.apikey;

import dev.conduit.server.auth.Roles;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 同一租户全部密钥合计限流（V0.7-A spec 第 7 节）：tenant-rate-limit=3 时两把限 20 的密钥同一秒第 4 次即 429，
 * 别的租户不受影响；一把密钥超出自己上限后的请求不占租户额度，同租户其他密钥照常放行。
 */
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
        long otherTenant = createTenant("ako-");
        Key other = createKey(bearer(login(createUser(otherTenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD)),
                "FULL", 3);

        // 第 5 次来自另一个租户：本租户已到上限时它照常 200
        List<MockHttpServletResponse> responses = burst(5, first, second, first, second, other).responses();
        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactly(200, 200, 200, 429, 200);
        MockHttpServletResponse rejected = responses.get(3);
        assertThat(rejected.getHeader("Retry-After")).isEqualTo("1");
        assertThat(rejected.getHeader("X-RateLimit-Limit")).isEqualTo("20");
        assertThat(rejected.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
    }

    @Test
    void floodingKeyDoesNotStarveTenant() throws Exception {
        long tenant = createTenant("aks-");
        String jwt = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        Key flooder = createKey(jwt, "FULL", 1);
        Key quiet = createKey(jwt, "FULL", 3);

        // flooder 同一秒连发 5 次：只有第 1 次占租户额度（1/3），其余 4 次是它自己的 429；quiet 随后 2 次都在租户上限内
        List<MockHttpServletResponse> responses = burst(7, flooder, flooder, flooder, flooder, flooder, quiet, quiet)
                .responses();
        assertThat(responses).extracting(MockHttpServletResponse::getStatus)
                .containsExactly(200, 429, 429, 429, 429, 200, 200);
        assertThat(responses.get(6).getHeader("X-RateLimit-Remaining")).isEqualTo("1");
    }
}
