package dev.conduit.server.forward;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** 批次正文的存储格式：每行一条数据的 JSON（JSON 会转义换行，不会撞上分隔符），整体 gzip。逐条发送时不必重新序列化，数值保持原文。 */
public final class ForwardBody {

    private ForwardBody() {
    }

    /** 压缩一批。 */
    public static byte[] pack(List<byte[]> records) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            for (int i = 0; i < records.size(); i++) {
                if (i > 0) {
                    gzip.write('\n');
                }
                gzip.write(records.get(i));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /** 还原为逐条的 JSON。 */
    public static List<String> unpack(byte[] body) {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(body))) {
            return List.of(new String(gzip.readAllBytes(), StandardCharsets.UTF_8).split("\n"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
