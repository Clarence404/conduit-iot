package dev.conduit.collector.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 本地缓存：先进先出、确认后才前进、重启续读、断电残行、超限丢最早的。 */
class FileQueueTest {

    @TempDir
    Path dir;

    private FileQueue open(long maxBytes) {
        return new FileQueue(dir, maxBytes, Duration.ofDays(7), 100);
    }

    @Test
    void keepsOrderAcrossSegmentsAndAdvancesOnlyOnCommit() throws Exception {
        try (FileQueue q = open(10_000)) {
            for (int i = 0; i < 50; i++) {
                q.append("line-" + i);
            }
            assertThat(q.peek(3, 1000)).containsExactly("line-0", "line-1", "line-2");
            assertThat(q.peek(2, 1000)).containsExactly("line-0", "line-1");
            q.commit();
            List<String> rest = new ArrayList<>();
            while (true) {
                List<String> batch = q.peek(7, 1000);
                if (batch.isEmpty()) {
                    break;
                }
                rest.addAll(batch);
                q.commit();
            }
            assertThat(rest).hasSize(48).startsWith("line-2").endsWith("line-49").doesNotHaveDuplicates();
            assertThat(q.pendingBytes()).isZero();
            assertThat(q.size()).isLessThanOrEqualTo(100);
        }
    }

    @Test
    void limitsABatchByBytesButAlwaysReturnsOne() throws Exception {
        try (FileQueue q = open(10_000)) {
            q.append("a".repeat(40));
            q.append("b".repeat(40));
            assertThat(q.peek(10, 50)).containsExactly("a".repeat(40));
            assertThat(q.peek(10, 5)).containsExactly("a".repeat(40));
        }
    }

    @Test
    void continuesAfterARestartAndDropsAnUnfinishedLine() throws Exception {
        try (FileQueue q = open(10_000)) {
            q.append("one");
            q.append("two");
            q.peek(1, 100);
            q.commit();
        }
        Files.writeString(dir.resolve("0000000001.log"), "half", StandardOpenOption.APPEND);
        try (FileQueue q = open(10_000)) {
            q.append("three");
            assertThat(q.peek(10, 1000)).containsExactly("two", "three");
        }
    }

    @Test
    void dropsTheOldestWhenFull() throws Exception {
        try (FileQueue q = open(300)) {
            for (int i = 0; i < 100; i++) {
                q.append("line-" + i);
                if (i == 5) {
                    q.peek(2, 1000);
                }
            }
            // 等确认期间开头已被丢弃：这次确认不能把位置拨回去
            q.commit();
            List<String> left = q.peek(1000, 10_000);
            assertThat(left).endsWith("line-99").doesNotContain("line-0").doesNotHaveDuplicates();
            assertThat(q.size()).isLessThanOrEqualTo(400);
            assertThat(q.droppedBytes()).isPositive();
        }
    }
}
