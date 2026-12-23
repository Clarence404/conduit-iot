package dev.conduit.server.ota;

import dev.conduit.server.web.ApiException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * 固件内容的分块存取（表 ota_package_chunk）。写入时每读满 1 MiB 插入一块、同时累加 SHA-256，读取时只取覆盖所需区间的块、
 * 逐块写出，任何时候内存里最多一块，不把整个文件读进内存（spec 第 3 节、第 13 节第 1 条）。
 * <p>经 {@link OtaPackageMapper} 访问，受租户拦截器过滤：调用方须在目标租户的上下文中调用；写入须在调用方的事务内
 * （上传失败时连同包行一起回滚）。上传（Task 1）与设备下载（Task 3）共用。
 */
@Component
public class OtaPackageStore {

    /** 块大小：恰好 1 MiB，最后一块可更小；seq 从 0 起。 */
    public static final int CHUNK_SIZE = 1024 * 1024;

    private final OtaPackageMapper mapper;

    public OtaPackageStore(OtaPackageMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 写入结果。
     *
     * @param size   实际字节数
     * @param sha256 SHA-256 小写十六进制
     */
    public record Written(long size, String sha256) {
    }

    /**
     * 从输入流读完全部内容并按 1 MiB 分块写入，同时计算 SHA-256。超限在读到第 {@code maxBytes + 1} 个字节时立即停止，
     * 不再读剩余内容。须在事务内调用：抛异常时已写入的块随事务回滚。
     *
     * @param tenantId  固件包所属租户（与包行一致，组合外键保证）
     * @param packageId 固件包 id（包行须已在本事务内插入）
     * @param in        上传内容；不由本方法关闭
     * @param maxBytes  大小上限（字节）
     * @return 实际大小与 SHA-256
     * @throws ApiException 400 FILE_TOO_LARGE（超过上限）、400 EMPTY_FILE（0 字节）、400 INVALID_REQUEST（读取失败）
     */
    public Written write(long tenantId, long packageId, InputStream in, long maxBytes) {
        MessageDigest digest = sha256();
        long total = 0;
        int seq = 0;
        try {
            while (true) {
                byte[] buf = new byte[CHUNK_SIZE];
                int n = in.readNBytes(buf, 0, CHUNK_SIZE);
                if (n == 0) {
                    break;
                }
                total += n;
                if (total > maxBytes) {
                    throw tooLarge(maxBytes);
                }
                digest.update(buf, 0, n);
                insertChunk(tenantId, packageId, seq++, n == CHUNK_SIZE ? buf : Arrays.copyOf(buf, n));
                if (n < CHUNK_SIZE) {
                    break;
                }
            }
        } catch (IOException e) {
            throw ApiException.badRequest("INVALID_REQUEST", "fileUnreadable");
        }
        if (total == 0) {
            throw emptyFile();
        }
        return new Written(total, HexFormat.of().formatHex(digest.digest()));
    }

    /**
     * 写出包内容的区间 [{@code from}, {@code toInclusive}]：只读 {@code seq} 在 {@code from / 1 MiB} 到
     * {@code toInclusive / 1 MiB} 之间的块，逐块写出（每次只持有一块）。调用方保证区间在文件范围内。
     *
     * @throws IOException          写出失败（如客户端断开）
     * @throws IllegalStateException 块缺失（包已被删除或数据不完整）
     */
    public void read(long packageId, long from, long toInclusive, OutputStream out) throws IOException {
        if (from < 0 || toInclusive < from) {
            throw new IllegalArgumentException("区间不合法: " + from + "-" + toInclusive);
        }
        int first = (int) (from / CHUNK_SIZE);
        int last = (int) (toInclusive / CHUNK_SIZE);
        for (int seq = first; seq <= last; seq++) {
            List<byte[]> rows = mapper.selectChunk(packageId, seq);
            if (rows.isEmpty() || rows.get(0) == null) {
                throw new IllegalStateException("固件块缺失: package=" + packageId + " seq=" + seq);
            }
            byte[] data = rows.get(0);
            int start = seq == first ? (int) (from % CHUNK_SIZE) : 0;
            int end = seq == last ? (int) (toInclusive % CHUNK_SIZE) : data.length - 1;
            if (end >= data.length) {
                throw new IllegalStateException("固件块长度不足: package=" + packageId + " seq=" + seq);
            }
            out.write(data, start, end - start + 1);
        }
    }

    /** 插入一块。单独成方法，测试可据此观察每次写入的块大小（断言不超过 1 MiB，即上传是流式的）。 */
    void insertChunk(long tenantId, long packageId, int seq, byte[] data) {
        mapper.insertChunk(tenantId, packageId, seq, data);
    }

    /**
     * 400 FILE_TOO_LARGE：上限整 MiB 时写「64 MiB」（变体 firmwareMib），否则写字节数（变体 firmwareBytes）。
     * 上传前按声明大小判断（{@code OtaPackageService}）与写入时按实际字节判断共用。
     */
    static ApiException tooLarge(long maxBytes) {
        return maxBytes % CHUNK_SIZE == 0
                ? ApiException.badRequest("FILE_TOO_LARGE", "firmwareMib", maxBytes / CHUNK_SIZE)
                : ApiException.badRequest("FILE_TOO_LARGE", "firmwareBytes", maxBytes);
    }

    /** 400 EMPTY_FILE：固件文件为 0 字节。 */
    static ApiException emptyFile() {
        return ApiException.badRequest("EMPTY_FILE", "firmware");
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
