package dev.conduit.server.report;

import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 一份报表的内容缓冲（V0.6-C spec 5.1、5.5）：CSV 经 UTF-8 编码后边写边 gzip 压缩到内存，同时统计<b>未压缩</b>字节数
 * （含 BOM；上限、附件判断与 {@code size_bytes} 都按未压缩计）。超过上限立即抛 {@link TooLargeException}，生成随之中止，
 * 不再读后续批次。单线程使用，不是线程安全的。
 */
public final class ReportContent {

    /** Writer 的缓冲大小；超限最多在多写这么多字节后才被发现（不影响判断结果）。 */
    private static final int BUFFER = 16 * 1024;

    private final long maxBytes;
    private final ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    private final GZIPOutputStream gzip;
    private final Counting counting;
    private final Writer writer;
    private byte[] result;

    /**
     * @param maxBytes 未压缩字节上限（{@code conduit.report.max-content-bytes}）
     */
    public ReportContent(long maxBytes) {
        this.maxBytes = maxBytes;
        try {
            this.gzip = new GZIPOutputStream(compressed, BUFFER);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.counting = new Counting(gzip);
        this.writer = new BufferedWriter(new OutputStreamWriter(counting, StandardCharsets.UTF_8), BUFFER);
    }

    /** 写出目标（UTF-8）。BOM 由调用方写（{@code ExportSupport.writeTo}）。 */
    public Writer writer() {
        return writer;
    }

    /** 已写出的未压缩字节数（Writer 缓冲中尚未刷出的部分不计；{@link #gzipped} 之后为最终值）。 */
    public long uncompressedBytes() {
        return counting.count;
    }

    /**
     * 刷出并结束压缩，返回 gzip 字节。可重复调用，之后不得再写。
     *
     * @throws TooLargeException 刷出缓冲时超过上限
     */
    public byte[] gzipped() {
        if (result == null) {
            try {
                writer.flush();
                gzip.finish();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            result = compressed.toByteArray();
        }
        return result;
    }

    /**
     * 把 gzip 内容解压写到 out（下载时流式写出，不整份解压进内存）。
     *
     * @throws IOException 解压或写出失败（含客户端断开）
     */
    public static void inflateTo(byte[] gz, OutputStream out) throws IOException {
        InputStream in;
        try {
            in = new GZIPInputStream(new ByteArrayInputStream(gz), BUFFER);
        } catch (IOException e) {
            throw new CorruptContentException(e);
        }
        byte[] buf = new byte[BUFFER];
        try (in) {
            while (true) {
                int n;
                try {
                    n = in.read(buf);
                } catch (IOException e) {
                    throw new CorruptContentException(e);   // 读的是内存里的字节：读失败只可能是内容损坏
                }
                if (n < 0) {
                    break;
                }
                out.write(buf, 0, n);                        // 写失败（含客户端断开）原样抛 IOException
            }
        }
        out.flush();
    }

    /** 存储的内容不是合法的 gzip（与写出失败、客户端断开区分开）。 */
    public static final class CorruptContentException extends RuntimeException {
        public CorruptContentException(IOException cause) {
            super("Report content is not valid gzip: " + cause.getClass().getSimpleName(), cause);
        }
    }

    /** 未压缩内容超过上限。 */
    public static final class TooLargeException extends RuntimeException {
        private final long bytes;

        public TooLargeException(long bytes) {
            super("Report content exceeds the limit: " + bytes + " bytes");
            this.bytes = bytes;
        }

        /** 发现超限时已写出的未压缩字节数（大于上限）。 */
        public long bytes() {
            return bytes;
        }
    }

    /** 统计经过的字节数并在超限时抛出，下游是 gzip。 */
    private final class Counting extends FilterOutputStream {
        private long count;

        Counting(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            check(1);
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            check(len);
            out.write(b, off, len);
        }

        private void check(int len) {
            count += len;
            if (count > maxBytes) {
                throw new TooLargeException(count);
            }
        }
    }
}
