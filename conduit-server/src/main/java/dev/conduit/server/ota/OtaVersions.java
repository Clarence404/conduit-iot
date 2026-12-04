package dev.conduit.server.ota;

import java.util.regex.Pattern;

/**
 * 固件版本号与上传文件名的规则（V0.4-C spec 第 3 节）。版本号规则由固件包与设备 {@code inform} 共用；
 * 平台不比较版本大小（允许降级），只按字符串相等判断「已是目标版本」。
 */
public final class OtaVersions {

    /** 版本号：字母或数字开头，其后最多 31 个字母、数字或 {@code . _ + -}，总长 1～32。 */
    private static final Pattern VERSION = Pattern.compile("^[0-9A-Za-z][0-9A-Za-z._+-]{0,31}$");

    /** 保存的文件名最多字符数（按 Unicode 码点截断，不拆开代理对）。 */
    static final int MAX_FILE_NAME = 128;

    private OtaVersions() {
    }

    /**
     * 判断版本号是否合法。
     *
     * @param v 版本号，可为 null
     * @return 非空且满足 {@code ^[0-9A-Za-z][0-9A-Za-z._+-]{0,31}$} 时为 true
     */
    public static boolean valid(String v) {
        return v != null && VERSION.matcher(v).matches();
    }

    /**
     * 规整上传文件名：去掉路径（取最后一个 {@code /} 或 {@code \} 之后的部分，兼容 Windows 浏览器上传的完整路径），
     * 控制字符替换为 {@code _}，最多保留 128 个字符（码点数，代理对放不下时整对舍去）。
     *
     * @param raw 客户端提交的原始文件名，可为 null
     * @return 规整后的文件名；原始值为 null 或只有路径时返回空串（调用方决定缺省名）
     */
    public static String sanitizeFileName(String raw) {
        if (raw == null) {
            return "";
        }
        int cut = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
        String name = raw.substring(cut + 1);
        StringBuilder out = new StringBuilder(Math.min(name.length(), MAX_FILE_NAME));
        int count = 0;
        for (int i = 0; i < name.length() && count < MAX_FILE_NAME; ) {
            int cp = name.codePointAt(i);
            out.appendCodePoint(Character.isISOControl(cp) ? '_' : cp);
            i += Character.charCount(cp);
            count++;
        }
        return out.toString();
    }
}
