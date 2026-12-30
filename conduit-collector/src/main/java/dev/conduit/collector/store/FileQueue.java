package dev.conduit.collector.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 还没被平台确认的数据，存在本地文件里（V1.1-B）：一行一条，按先后追加，平台确认后才往前走。
 * 文件每 16 MB 换一个，读完的删掉；超过总大小或保存天数时从最早的文件丢起。程序或机器重启后从上次确认的位置继续；
 * 最后一行没写完（断电）时丢掉那一行。线程安全。
 */
public final class FileQueue implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(FileQueue.class);
    private static final String SUFFIX = ".log";

    private final Path dir;
    private final long segmentBytes;
    private final long maxBytes;
    private final long maxAgeMillis;
    /** 编号 → 大小。最后一个是正在写的。 */
    private final TreeMap<Long, Long> segments = new TreeMap<>();
    private RandomAccessFile writer;
    private long readSegment;
    private long readOffset;
    /** 上次 peek 的末尾，commit 时前进到这里。 */
    private long peekedSegment;
    private long peekedOffset;
    private long dropped;

    public FileQueue(Path dir, long maxBytes, Duration maxAge) {
        this(dir, maxBytes, maxAge, 16 * 1024 * 1024);
    }

    FileQueue(Path dir, long maxBytes, Duration maxAge, long segmentBytes) {
        this.dir = dir;
        this.maxBytes = maxBytes;
        this.maxAgeMillis = maxAge.toMillis();
        this.segmentBytes = segmentBytes;
        try {
            Files.createDirectories(dir);
            load();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open the local data directory " + dir, e);
        }
    }

    private void load() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(f -> f.getFileName().toString().matches("\\d+\\.log")).toList()) {
                String name = f.getFileName().toString();
                segments.put(Long.parseLong(name.substring(0, name.length() - SUFFIX.length())), Files.size(f));
            }
        }
        if (segments.isEmpty()) {
            segments.put(1L, 0L);
        }
        openWriter();
        readSegment = segments.firstKey();
        Path position = dir.resolve("position");
        if (Files.exists(position)) {
            String[] parts = Files.readString(position).trim().split(" ");
            if (parts.length == 2 && segments.containsKey(Long.parseLong(parts[0]))) {
                readSegment = Long.parseLong(parts[0]);
                readOffset = Math.min(Long.parseLong(parts[1]), segments.get(readSegment));
            }
        }
        while (segments.firstKey() < readSegment) {
            delete(segments.firstKey());
        }
        peekedSegment = readSegment;
        peekedOffset = readOffset;
    }

    /** 打开最后一个文件继续写，截掉没写完的最后一行。 */
    private void openWriter() throws IOException {
        long last = segments.lastKey();
        writer = new RandomAccessFile(file(last).toFile(), "rw");
        long end = writer.length();
        while (end > 0) {
            writer.seek(end - 1);
            if (writer.read() == '\n') {
                break;
            }
            end--;
        }
        writer.setLength(end);
        writer.seek(end);
        segments.put(last, end);
    }

    /** 追加一条（不能含换行）。 */
    public synchronized void append(String line) throws IOException {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        long last = segments.lastKey();
        if (segments.get(last) + bytes.length > segmentBytes && segments.get(last) > 0) {
            writer.getFD().sync();
            writer.close();
            last++;
            segments.put(last, 0L);
            openWriter();
            trim();
        }
        writer.write(bytes);
        segments.merge(last, (long) bytes.length, Long::sum);
    }

    /** 刷到磁盘；由调用方定期执行，断电最多丢这段时间的数据。 */
    public synchronized void sync() throws IOException {
        writer.getFD().sync();
    }

    /**
     * 取最早的若干条，不前进。同一批没有 {@link #commit()} 之前再取，得到的开头相同。
     *
     * @param maxItems 最多几条
     * @param maxBytes 合计字节上限；第一条总会返回
     */
    public synchronized List<String> peek(int maxItems, int maxBytes) throws IOException {
        List<String> lines = new ArrayList<>();
        long segment = readSegment;
        long offset = readOffset;
        int bytes = 0;
        while (lines.size() < maxItems) {
            if (offset >= segments.get(segment)) {
                Long next = segments.higherKey(segment);
                if (next == null) {
                    break;
                }
                segment = next;
                offset = 0;
                continue;
            }
            byte[] chunk = new byte[(int) Math.min(maxBytes + 1024L, segments.get(segment) - offset)];
            try (RandomAccessFile f = new RandomAccessFile(file(segment).toFile(), "r")) {
                f.seek(offset);
                f.readFully(chunk);
            }
            int from = 0;
            boolean full = false;
            for (int i = 0; i < chunk.length && lines.size() < maxItems; i++) {
                if (chunk[i] != '\n') {
                    continue;
                }
                if (!lines.isEmpty() && bytes + i - from > maxBytes) {
                    full = true;
                    break;
                }
                lines.add(new String(chunk, from, i - from, StandardCharsets.UTF_8));
                bytes += i - from + 1;
                from = i + 1;
            }
            if (from == 0 && !full) {
                if (lines.isEmpty()) {
                    // 一行比上限还长，不可能是本程序写的：跳过这个文件剩下的部分，免得永远卡住
                    log.warn("Skipping unreadable local data in {}", file(segment).getFileName());
                    offset = segments.get(segment);
                    continue;
                }
                break;
            }
            offset += from;
            if (full) {
                break;
            }
        }
        peekedSegment = segment;
        peekedOffset = offset;
        return lines;
    }

    /** 上次 {@link #peek} 的内容已被平台确认，前进并删掉读完的文件。 */
    public synchronized void commit() throws IOException {
        if (peekedSegment < segments.firstKey()) {
            // 等确认期间最早的文件已因超限丢弃
            return;
        }
        readSegment = peekedSegment;
        readOffset = peekedOffset;
        savePosition();
        while (segments.firstKey() < readSegment) {
            delete(segments.firstKey());
        }
    }

    private void savePosition() throws IOException {
        Path tmp = dir.resolve("position.tmp");
        Files.writeString(tmp, readSegment + " " + readOffset);
        Files.move(tmp, dir.resolve("position"), StandardCopyOption.REPLACE_EXISTING);
    }

    /** 超过总大小或保存天数时，从最早的文件丢起；正在写的不丢。 */
    private void trim() throws IOException {
        long oldest = System.currentTimeMillis() - maxAgeMillis;
        while (segments.size() > 1 && (size() > maxBytes
                || Files.getLastModifiedTime(file(segments.firstKey())).toMillis() < oldest)) {
            long first = segments.firstKey();
            if (first >= readSegment) {
                dropped += segments.get(first) - (first == readSegment ? readOffset : 0);
                log.warn("Local data limit reached, dropped the oldest unsent data ({} bytes in total)", dropped);
                readSegment = segments.higherKey(first);
                readOffset = 0;
                savePosition();
            }
            delete(first);
        }
    }

    private void delete(long segment) throws IOException {
        Files.deleteIfExists(file(segment));
        segments.remove(segment);
    }

    /** 本地文件合计字节数。 */
    public synchronized long size() {
        return segments.values().stream().mapToLong(Long::longValue).sum();
    }

    /** 还没确认的字节数。 */
    public synchronized long pendingBytes() {
        return segments.tailMap(readSegment, true).values().stream().mapToLong(Long::longValue).sum() - readOffset;
    }

    /** 因超限丢掉的字节数（本次启动以来）。 */
    public synchronized long droppedBytes() {
        return dropped;
    }

    private Path file(long segment) {
        return dir.resolve("%010d%s".formatted(segment, SUFFIX));
    }

    @Override
    public synchronized void close() throws IOException {
        writer.getFD().sync();
        writer.close();
    }
}
