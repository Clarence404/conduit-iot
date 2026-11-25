package dev.conduit.server.command;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link CommandIds} 的单元测试：格式、唯一与按生成顺序字典序不减、并发不重复。 */
class CommandIdsTest {

    private static final String PATTERN = "^c-[0-9A-HJKMNP-TV-Z]{26}$";

    @Test
    void formatIsPrefixedCrockfordUlid() {
        String id = CommandIds.next();
        assertThat(id).matches(PATTERN).hasSize(28);
    }

    @Test
    void tenThousandIdsAreUniqueAndNonDecreasing() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            ids.add(CommandIds.next());
        }
        assertThat(new HashSet<>(ids)).hasSize(10_000);
        for (int i = 1; i < ids.size(); i++) {
            assertThat(ids.get(i).compareTo(ids.get(i - 1))).as("index %d", i).isGreaterThanOrEqualTo(0);
            assertThat(ids.get(i)).matches(PATTERN);
        }
    }

    @Test
    void timestampPrefixEncodesCurrentMillis() {
        long before = System.currentTimeMillis();
        String id = CommandIds.next();
        long after = System.currentTimeMillis();
        long ts = CommandIds.timestampOf(id);
        assertThat(ts).isBetween(before, after);
    }

    @Test
    void concurrentGenerationHasNoDuplicates() throws Exception {
        Set<String> ids = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        for (int t = 0; t < 8; t++) {
            pool.submit(() -> {
                for (int i = 0; i < 2_000; i++) {
                    ids.add(CommandIds.next());
                }
            });
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        assertThat(ids).hasSize(16_000);
    }
}
