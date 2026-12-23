package dev.conduit.server.apikey;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;

import static org.assertj.core.api.Assertions.assertThat;

/** API 密钥文本的生成、解析、哈希与日志清洗（V0.7-A spec 5.1）。 */
class ApiKeyTokensTest {

    private static final String TOKEN_PATTERN = "^cdk_[a-z2-7]{12}_[A-Za-z0-9_-]{43}$";
    private static final String SECRET = "A".repeat(43);

    @Test
    void generateFormat() {
        SecureRandom random = new SecureRandom();
        for (int i = 0; i < 50; i++) {
            ApiKeyTokens.Generated g = ApiKeyTokens.generate(random);
            assertThat(g.token()).matches(TOKEN_PATTERN);
            assertThat(g.token()).isEqualTo("cdk_" + g.keyId() + "_" + g.secret());
            assertThat(g.keyId()).matches("[a-z2-7]{12}");
            assertThat(g.secret()).hasSize(43);
            assertThat(g.secretHash()).matches("[0-9a-f]{64}").isEqualTo(ApiKeyTokens.hash(g.secret()));
            assertThat(ApiKeyTokens.parse(g.token())).contains(new ApiKeyTokens.Parsed(g.keyId(), g.secret()));
        }
        assertThat(ApiKeyTokens.displayPrefix("abcdefghijkl")).isEqualTo("cdk_abcdefghijkl_…");
    }

    @Test
    void parseRejects() {
        assertThat(ApiKeyTokens.parse(null)).isEmpty();
        assertThat(ApiKeyTokens.parse("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.abc")).isEmpty();
        assertThat(ApiKeyTokens.parse("cdk_abcdefghijk_" + SECRET)).isEmpty();          // keyId 11 位
        assertThat(ApiKeyTokens.parse("cdk_abcdefghijklm_" + SECRET)).isEmpty();        // keyId 13 位
        assertThat(ApiKeyTokens.parse("cdk_abcdefghijkl_" + SECRET + "A")).isEmpty();   // secret 44 位
        assertThat(ApiKeyTokens.parse("cdk_Abcdefghijkl_" + SECRET)).isEmpty();         // 大写
        assertThat(ApiKeyTokens.parse("cdk_0bcdefghijkl_" + SECRET)).isEmpty();
        assertThat(ApiKeyTokens.parse("cdk_1bcdefghijkl_" + SECRET)).isEmpty();
        assertThat(ApiKeyTokens.parse("cdk_8bcdefghijkl_" + SECRET)).isEmpty();
        assertThat(ApiKeyTokens.parse("cdk_abcdefghijkl_" + "A".repeat(42) + "=")).isEmpty();
        assertThat(ApiKeyTokens.parse("cdk_abcdefghijkl_" + SECRET)).isPresent();
    }

    @Test
    void matchesConstantTime() {
        String hash = ApiKeyTokens.hash(SECRET);
        assertThat(ApiKeyTokens.matches(SECRET, hash)).isTrue();
        assertThat(ApiKeyTokens.matches("A".repeat(42) + "B", hash)).isFalse();
        assertThat(ApiKeyTokens.matches(SECRET, null)).isFalse();
        assertThat(ApiKeyTokens.matches(null, hash)).isFalse();
    }

    @Test
    void safeKeyIdForLog() {
        assertThat(ApiKeyTokens.safeKeyIdForLog("ab\ncd")).isEqualTo("ab_cd");
        assertThat(ApiKeyTokens.safeKeyIdForLog("x".repeat(40))).isEqualTo("x".repeat(16));
        assertThat(ApiKeyTokens.safeKeyIdForLog(null)).isEmpty();
    }
}
