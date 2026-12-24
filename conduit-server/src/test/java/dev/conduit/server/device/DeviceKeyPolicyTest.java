package dev.conduit.server.device;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import dev.conduit.server.security.KeyGenerator;
import dev.conduit.server.web.ApiException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 设备 Key 规则：自定义 Key 的格式边界、保留前缀，以及平台生成 Key 时避开保留表与已有设备。 */
class DeviceKeyPolicyTest {

    @BeforeAll
    static void tableInfo() {
        // 单元测试没有 Spring 容器，手动登记实体元数据，Lambda 查询条件才能解析列名
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Device.class);
    }

    private final KeyGenerator generator = mock(KeyGenerator.class);
    private final DeviceKeyTombstoneMapper tombstones = mock(DeviceKeyTombstoneMapper.class);
    private final DeviceMapper devices = mock(DeviceMapper.class);
    private final DeviceKeyPolicy policy = new DeviceKeyPolicy(generator, tombstones, devices);

    @Test
    void lengthBoundariesAreFourToThirtyTwo() {
        assertThat(policy.checkCustom("abc")).isNotNull();
        assertThat(policy.checkCustom("abcd")).isNull();
        assertThat(policy.checkCustom("a".repeat(32))).isNull();
        assertThat(policy.checkCustom("a".repeat(33))).isNotNull();
    }

    @Test
    void firstCharacterMustBeLetterOrDigit() {
        assertThat(policy.checkCustom("1abc")).isNull();
        assertThat(policy.checkCustom("_abc")).isNotNull();
        assertThat(policy.checkCustom("-abc")).isNotNull();
        assertThat(policy.checkCustom(".abc")).isNotNull();
        assertThat(policy.checkCustom("SN-001_a.b")).isNull();
        assertThat(policy.checkCustom("ab cd")).isNotNull();
        assertThat(policy.checkCustom("设备设备设备设备")).isNotNull();
        assertThat(policy.checkCustom(null)).isNotNull();
    }

    @Test
    void conduitPrefixIsRejectedCaseInsensitively() {
        assertThat(policy.checkCustom("Conduit-x")).isEqualTo(dev.conduit.common.device.DeviceKeyRules.Violation.RESERVED_PREFIX);
        assertThat(policy.checkCustom("CONDUIT1")).isNotNull();
        assertThat(policy.checkCustom("my-conduit")).isNull();
    }

    @Test
    void generateSkipsTombstoned() {
        when(generator.deviceKey()).thenReturn("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb");
        when(tombstones.findReserved(any())).thenAnswer(inv -> {
            Collection<String> keys = inv.getArgument(0);
            return keys.contains("aaaaaaaaaaaaaaaa") ? List.of("aaaaaaaaaaaaaaaa") : List.of();
        });
        when(devices.selectList(any())).thenReturn(List.of());

        assertThat(policy.generate()).isEqualTo("bbbbbbbbbbbbbbbb");
    }

    @Test
    void generateSkipsExistingDeviceAndAvoidList() {
        when(generator.deviceKey()).thenReturn("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb", "cccccccccccccccc");
        when(tombstones.findReserved(any())).thenReturn(List.of());
        Device existing = new Device();
        existing.setDeviceKey("bbbbbbbbbbbbbbbb");
        when(devices.selectList(any())).thenReturn(List.of(existing), List.of());

        assertThat(policy.generateBatch(1, Set.of("aaaaaaaaaaaaaaaa"))).containsExactly("cccccccccccccccc");
    }

    @Test
    void generateGivesUpAfterFiveAttempts() {
        when(generator.deviceKey()).thenReturn("conduit000000000");

        assertThatThrownBy(policy::generate).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.status().value()).isEqualTo(500));
    }

    @Test
    void tombstonedOfEmptyCollectionDoesNotQuery() {
        assertThat(policy.tombstoned(Set.of())).isEmpty();
    }
}
