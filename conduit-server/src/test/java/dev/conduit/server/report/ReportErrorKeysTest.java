package dev.conduit.server.report;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 报表校验辅助方法的目录键检查（国际化 A）：{@code ReportScheduleService.invalid(path, "变体")} 与
 * {@code ReportRequestReader.invalid(path, "变体")}、{@link ReportRequestReader.TextVariants} 的变体不经
 * {@code ApiException} 字面量调用，{@code ApiExceptionUsageTest} 看不到；这里逐个确认两种语言的目录都有对应的键，
 * 否则 detail 会退化为错误码本身。
 */
class ReportErrorKeysTest {

    private static final Path DIR = Path.of("src/main/java/dev/conduit/server/report");
    /** 本类自己的 {@code invalid(path, "变体")}：INVALID_REQUEST。 */
    private static final Pattern LOCAL = Pattern.compile("(?<![.\\w])invalid\\(([^,;()]+|[^,;]*\\([^)]*\\)[^,;]*),\\s*\"(\\w+)\"");
    /** {@code ReportRequestReader.invalid(path, "变体")}：INVALID_REPORT_PARAMS。 */
    private static final Pattern READER = Pattern.compile("ReportRequestReader\\.invalid\\(([^,;]+),\\s*\"(\\w+)\"");

    @Test
    void helperVariantsHaveText() throws IOException {
        String service = Files.readString(DIR.resolve("ReportScheduleService.java"), StandardCharsets.UTF_8);
        String reader = Files.readString(DIR.resolve("ReportRequestReader.java"), StandardCharsets.UTF_8);
        List<String> keys = new ArrayList<>();
        collect(LOCAL, service, "error.INVALID_REQUEST.", keys);
        collect(READER, service, "error.INVALID_REPORT_PARAMS.", keys);
        collect(LOCAL, reader, "error.INVALID_REPORT_PARAMS.", keys);
        for (ReportRequestReader.TextVariants v : List.of(ReportRequestReader.DEVICE_TEXTS,
                ReportRequestReader.PROPERTY_TEXTS)) {
            keys.add("error.INVALID_REPORT_PARAMS." + v.count());
            keys.add("error.INVALID_REPORT_PARAMS." + v.blank());
            keys.add("error.INVALID_REPORT_PARAMS." + v.duplicate());
        }
        assertThat(keys).hasSizeGreaterThan(30);
        Properties zh = load("messages_zh_CN.properties");
        Properties en = load("messages_en.properties");
        assertThat(keys).allSatisfy(k -> {
            assertThat(zh).as("zh " + k).containsKey(k);
            assertThat(en).as("en " + k).containsKey(k);
        });
    }

    private static void collect(Pattern p, String text, String prefix, List<String> out) {
        Matcher m = p.matcher(text);
        while (m.find()) {
            out.add(prefix + m.group(2));
        }
    }

    private static Properties load(String name) throws IOException {
        try (InputStream in = ReportErrorKeysTest.class.getClassLoader().getResourceAsStream("i18n/" + name)) {
            assertThat(in).as(name).isNotNull();
            Properties p = new Properties();
            p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            return p;
        }
    }
}
