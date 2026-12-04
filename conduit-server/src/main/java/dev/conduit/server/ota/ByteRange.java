package dev.conduit.server.ota;

import java.util.Locale;
import java.util.Optional;

/**
 * 固件下载的单段字节区间 [{@link #from}, {@link #toInclusive}]（V0.4-C spec 4.2，RFC 9110 Range）。
 * 只支持单段：设备断点续传只需要 {@code bytes=<已下载>-}，多段响应（multipart/byteranges）没有用处。
 *
 * @param from        起点（含），≥ 0
 * @param toInclusive 终点（含），&lt; 文件大小
 */
public record ByteRange(long from, long toInclusive) {

    /** 区间字节数。 */
    public long length() {
        return toInclusive - from + 1;
    }

    /**
     * 解析 {@code Range} 请求头。
     * <ul>
     *   <li>null / 空白、单位不是 {@code bytes}、多段、写法不合法 → empty（按无 Range 处理，返回 200 全文件，RFC 允许忽略）；</li>
     *   <li>{@code bytes=a-b}：终点超出文件时截到最后一字节；{@code bytes=a-}：到文件末尾；
     *       {@code bytes=-n}：最后 n 字节（n 大于文件时为整个文件）；</li>
     *   <li>起点 ≥ 文件大小、起点大于终点、{@code bytes=-0} → {@link RangeNotSatisfiableException}（416）。</li>
     * </ul>
     *
     * @param header 请求头原文
     * @param size   文件大小（字节，&gt; 0）
     */
    public static Optional<ByteRange> parse(String header, long size) {
        if (header == null || header.isBlank()) {
            return Optional.empty();
        }
        String h = header.strip();
        int eq = h.indexOf('=');
        if (eq < 0 || !h.substring(0, eq).strip().toLowerCase(Locale.ROOT).equals("bytes")) {
            return Optional.empty();
        }
        String spec = h.substring(eq + 1).strip();
        if (spec.indexOf(',') >= 0) {
            return Optional.empty();
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return Optional.empty();
        }
        String first = spec.substring(0, dash).strip();
        String last = spec.substring(dash + 1).strip();
        if (first.isEmpty()) {
            // 后缀：最后 n 字节
            if (!digits(last)) {
                return Optional.empty();
            }
            long n = number(last);
            if (n == 0) {
                throw new RangeNotSatisfiableException(size);
            }
            return Optional.of(new ByteRange(Math.max(0, size - n), size - 1));
        }
        if (!digits(first) || (!last.isEmpty() && !digits(last))) {
            return Optional.empty();
        }
        long from = number(first);
        long to = last.isEmpty() ? size - 1 : number(last);
        if (from >= size || from > to) {
            throw new RangeNotSatisfiableException(size);
        }
        return Optional.of(new ByteRange(from, Math.min(to, size - 1)));
    }

    private static boolean digits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /** 纯数字串转 long；超出 long 范围按 {@link Long#MAX_VALUE}（必然超出文件大小）。 */
    private static long number(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Range 无法满足（416）：响应须带 {@code Content-Range: bytes *}{@code /<size>}。
     */
    public static class RangeNotSatisfiableException extends RuntimeException {

        private final long size;

        public RangeNotSatisfiableException(long size) {
            super("Range not satisfiable", null, false, false);
            this.size = size;
        }

        /** 文件大小，用于 {@code Content-Range: bytes *}{@code /<size>}。 */
        public long size() {
            return size;
        }
    }
}
