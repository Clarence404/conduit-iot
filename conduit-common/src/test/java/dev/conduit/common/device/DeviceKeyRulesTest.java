package dev.conduit.common.device;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link DeviceKeyRules} 单元测试：与 server 自定义 Key 规则一致（格式 + 保留前缀 conduit）。 */
class DeviceKeyRulesTest {

    @ParameterizedTest
    @ValueSource(strings = {"meter-001", "abcd", "a1b2c3d4e5f6g7h8", "SN.2026_01-x", "0abc",
            "a2345678901234567890123456789012"})
    void acceptsValidKeys(String key) {
        assertThat(DeviceKeyRules.isValid(key)).isTrue();
        assertThat(DeviceKeyRules.violation(key)).isNull();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"abc", "-abc", "_abc", ".abc", "ab cd", "ab/cd", "ab+cd", "电表0001",
            "a23456789012345678901234567890123", "conduit-transport", "CONDUIT1", "Conduit.x"})
    void rejectsInvalidKeys(String key) {
        assertThat(DeviceKeyRules.isValid(key)).isFalse();
        assertThat(DeviceKeyRules.violation(key)).isNotNull();
    }
}
