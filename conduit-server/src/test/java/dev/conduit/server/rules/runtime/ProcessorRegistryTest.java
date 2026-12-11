package dev.conduit.server.rules.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** {@link ProcessorRegistry} 单元测试。 */
class ProcessorRegistryTest {

    @Test
    void duplicateIdFails() {
        assertThatThrownBy(() -> TestProcessors.registry(
                new TestProcessors.Recorder("a", Set.of("r")), new TestProcessors.Recorder("a", Set.of("r"))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void allAndGet() {
        var reg = TestProcessors.registry(new TestProcessors.Recorder("a", Set.of("r")));
        assertThat(reg.all()).hasSize(1);
        assertThat(reg.get("a")).isNotNull();
        assertThat(reg.get("zz")).isNull();
    }
}
