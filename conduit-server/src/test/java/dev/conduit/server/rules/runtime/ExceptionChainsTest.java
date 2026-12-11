package dev.conduit.server.rules.runtime;

import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link ExceptionChains} 的单元测试：包装链、未命中与成环。 */
class ExceptionChainsTest {

    @Test
    void findsWrappedCause() {
        LeaseLostException lost = new LeaseLostException(new StreamRef(1, 0), 3);
        RuntimeException wrapped = new IllegalStateException("outer", new RuntimeException("mid", lost));
        assertThat(ExceptionChains.find(wrapped, SideEffectFailedException.class, LeaseLostException.class))
                .isSameAs(lost);
        assertThat(ExceptionChains.find(wrapped, DuplicateKeyException.class)).isNull();
        assertThat(ExceptionChains.find(null, DuplicateKeyException.class)).isNull();
    }

    @Test
    void stopsOnCycle() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);
        assertThat(ExceptionChains.find(a, DuplicateKeyException.class)).isNull();
    }
}
