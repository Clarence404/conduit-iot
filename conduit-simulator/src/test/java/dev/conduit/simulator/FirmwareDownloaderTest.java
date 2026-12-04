package dev.conduit.simulator;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link FirmwareDownloader}：完整下载与校验、校验值不符、断开后带 Range 续传、每满 25 % 回调一次。 */
class FirmwareDownloaderTest {

    private static final String TOKEN = "test-token";
    private final FirmwareDownloader downloader = new FirmwareDownloader();

    private static byte[] content(int size) {
        byte[] data = new byte[size];
        new Random(7).nextBytes(data);
        return data;
    }

    @Test
    void completeDownloadVerifiesAndReportsQuarters() throws Exception {
        byte[] data = content(300_001);
        List<Integer> percents = new CopyOnWriteArrayList<>();
        try (FirmwareServer server = new FirmwareServer(data, TOKEN)) {
            boolean ok = downloader.download(server.uri("u-1"), TOKEN, data.length, FirmwareServer.sha256(data),
                    percents::add);

            assertThat(ok).isTrue();
            assertThat(percents).containsExactly(25, 50, 75, 100);
            assertThat(server.ranges).containsExactly("");
        }
    }

    @Test
    void checksumMismatchReturnsFalse() throws Exception {
        byte[] data = content(1000);
        try (FirmwareServer server = new FirmwareServer(data, TOKEN)) {
            assertThat(downloader.download(server.uri("u-2"), TOKEN, data.length, "0".repeat(64), p -> { }))
                    .isFalse();
        }
    }

    @Test
    void wrongTokenOrSizeReturnsFalse() throws Exception {
        byte[] data = content(1000);
        try (FirmwareServer server = new FirmwareServer(data, TOKEN)) {
            String sha = FirmwareServer.sha256(data);
            assertThat(downloader.download(server.uri("u-3"), "other", data.length, sha, p -> { })).isFalse();
            assertThat(downloader.download(server.uri("u-3"), TOKEN, data.length + 1, sha, p -> { })).isFalse();
        }
    }

    @Test
    void interruptedDownloadResumesWithRange() throws Exception {
        byte[] data = content(200_000);
        List<Integer> percents = new CopyOnWriteArrayList<>();
        try (FirmwareServer server = new FirmwareServer(data, TOKEN).truncateFirstResponse()) {
            boolean ok = downloader.download(server.uri("u-4"), TOKEN, data.length, FirmwareServer.sha256(data),
                    percents::add);

            assertThat(ok).isTrue();
            assertThat(server.ranges).containsExactly("", "bytes=" + data.length / 2 + "-");
            // 续传不重复报已报过的百分比
            assertThat(percents).containsExactly(25, 50, 75, 100);
        }
    }
}
