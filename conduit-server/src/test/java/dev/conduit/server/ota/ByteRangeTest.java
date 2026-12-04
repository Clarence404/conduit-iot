package dev.conduit.server.ota;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ByteRange#parse} 的单元测试：单段闭区间、跨块、开区间、后缀、末端截断、多段与非法写法按无 Range 处理（200 全文件）、
 * 越界与反向区间 416。
 */
class ByteRangeTest {

    private static final long SIZE = 3L * 1024 * 1024 + 7;

    @Test
    void firstByte() {
        assertThat(ByteRange.parse("bytes=0-0", SIZE)).contains(new ByteRange(0, 0));
        assertThat(new ByteRange(0, 0).length()).isEqualTo(1);
    }

    @Test
    void acrossChunkBoundary() {
        assertThat(ByteRange.parse("bytes=1048575-1048576", SIZE)).contains(new ByteRange(1048575, 1048576));
    }

    @Test
    void openEnded() {
        assertThat(ByteRange.parse("bytes=10-", SIZE)).contains(new ByteRange(10, SIZE - 1));
        assertThat(ByteRange.parse("bytes=" + (SIZE - 1) + "-", SIZE)).contains(new ByteRange(SIZE - 1, SIZE - 1));
    }

    @Test
    void suffix() {
        assertThat(ByteRange.parse("bytes=-5", SIZE)).contains(new ByteRange(SIZE - 5, SIZE - 1));
        // 后缀长于文件：整个文件
        assertThat(ByteRange.parse("bytes=-" + (SIZE + 100), SIZE)).contains(new ByteRange(0, SIZE - 1));
    }

    @Test
    void endBeyondSizeIsClamped() {
        assertThat(ByteRange.parse("bytes=5-" + (SIZE + 1000), SIZE)).contains(new ByteRange(5, SIZE - 1));
        assertThat(ByteRange.parse("bytes=5-99999999999999999999999", SIZE)).contains(new ByteRange(5, SIZE - 1));
    }

    @Test
    void noRangeMultiRangeAndOtherUnitsServeWholeFile() {
        assertThat(ByteRange.parse(null, SIZE)).isEmpty();
        assertThat(ByteRange.parse("", SIZE)).isEmpty();
        assertThat(ByteRange.parse("bytes=0-1,5-6", SIZE)).isEmpty();
        assertThat(ByteRange.parse("items=0-1", SIZE)).isEmpty();
        assertThat(ByteRange.parse("bytes=abc", SIZE)).isEmpty();
        assertThat(ByteRange.parse("bytes=-", SIZE)).isEmpty();
        assertThat(ByteRange.parse("bytes=1-x", SIZE)).isEmpty();
    }

    @Test
    void unitIsCaseInsensitiveAndWhitespaceTolerated() {
        assertThat(ByteRange.parse("Bytes= 3-4 ", SIZE)).isEqualTo(Optional.of(new ByteRange(3, 4)));
    }

    @Test
    void reversedOrStartBeyondSizeIs416() {
        assertThatThrownBy(() -> ByteRange.parse("bytes=5-2", SIZE))
                .isInstanceOfSatisfying(ByteRange.RangeNotSatisfiableException.class,
                        e -> assertThat(e.size()).isEqualTo(SIZE));
        assertThatThrownBy(() -> ByteRange.parse("bytes=" + SIZE + "-", SIZE))
                .isInstanceOf(ByteRange.RangeNotSatisfiableException.class);
        assertThatThrownBy(() -> ByteRange.parse("bytes=" + (SIZE + 5) + "-" + (SIZE + 9), SIZE))
                .isInstanceOf(ByteRange.RangeNotSatisfiableException.class);
        assertThatThrownBy(() -> ByteRange.parse("bytes=-0", SIZE))
                .isInstanceOf(ByteRange.RangeNotSatisfiableException.class);
        assertThatThrownBy(() -> ByteRange.parse("bytes=99999999999999999999-", SIZE))
                .isInstanceOf(ByteRange.RangeNotSatisfiableException.class);
    }
}
