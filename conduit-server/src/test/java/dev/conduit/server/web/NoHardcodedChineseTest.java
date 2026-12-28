package dev.conduit.server.web;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 主代码中文字面量守护（国际化 B）：返回给用户的文字一律放进错误目录 {@code i18n/messages_*.properties}，按语言取。
 * 注释、日志、异常构造（不返回调用方）与接口文档分组 {@code @Tag}（OpenApiConfig 按语言替换）不检查；其余只允许 {@link #ALLOWED} 中的文件，各附理由。
 */
class NoHardcodedChineseTest {

    private static final Path ROOT = Path.of("src/main/java/dev/conduit/server");
    private static final Pattern HAN = Pattern.compile("[\\u3000-\\u303f\\u4e00-\\u9fff\\uff00-\\uffef]");
    /** 文本块、字符串、字符、块注释、行注释。 */
    private static final Pattern TOKEN = Pattern.compile(
            "\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*+\"|'(?:\\\\.|[^'\\\\])'|/\\*[\\s\\S]*?\\*/|//[^\\n]*");
    private static final Pattern LITERAL = Pattern.compile("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*+\"");
    /** 不返回调用方的语句：日志与直接构造的 JDK 异常（业务异常不接受文字，见 ApiExceptionUsageTest）。 */
    private static final Pattern INTERNAL = Pattern.compile(
            "\\blog\\.\\w+\\([^;]*;|new \\w*(?:Exception|Error)\\([^;]*;|@Tag\\([^;{]*?\\)\\s");

    /** 允许出现中文字面量的文件 → 理由。 */
    private static final Map<String, String> ALLOWED = Map.ofEntries(
            Map.entry("web/StoredText.java", "已存中文的识别句式"),
            Map.entry("web/ErrorMessages.java", "中文列表分隔符"),
            Map.entry("alarm/AlarmReconciler.java", "存库说明，显示时由 StoredText 识别"),
            Map.entry("alarm/AlarmWorkflowService.java", "同上"),
            Map.entry("alarm/AlarmWriter.java", "同上"),
            Map.entry("alarm/processor/DailyProcessor.java", "同上"),
            Map.entry("alarm/processor/OfflineProcessor.java", "同上"),
            Map.entry("alarm/processor/ThresholdProcessor.java", "同上"),
            Map.entry("batch/BatchContext.java", "同上"),
            Map.entry("replay/ReplayRunner.java", "同上"),
            Map.entry("report/ReportSendWorker.java", "同上"),
            Map.entry("authorization/PermissionCatalog.java", "内置角色名，界面按角色键翻译"),
            Map.entry("pipeline/codec/FlatJsonDecoder.java", "编解码器名，界面按名称翻译"),
            Map.entry("pipeline/codec/StandardJsonDecoder.java", "同上"),
            Map.entry("apikey/ApiAuditQueue.java", "指标说明"),
            Map.entry("apikey/ApiKeyAuthFilter.java", "指标说明"),
            Map.entry("apikey/ApiKeyAuthenticator.java", "指标说明"),
            Map.entry("apikey/PlatformApiKeyAuthenticator.java", "指标说明"),
            Map.entry("apikey/RedisApiKeyRateLimiter.java", "指标说明"),
            Map.entry("mqttauth/MqttAuthService.java", "指标说明"),
            Map.entry("pipeline/PipelineProcessor.java", "指标说明"),
            Map.entry("webhook/WebhookDispatcher.java", "指标说明"),
            Map.entry("forward/ForwardDispatcher.java", "指标说明"),
            Map.entry("rollup/RollupScheduler.java", "指标说明"),
            Map.entry("tenant/system/ReportScheduleSystemMapper.java", "SQL 内的注释"));

    /** 一段源码中会返回给用户的中文字面量。 */
    static List<String> chineseLiterals(String source) {
        // 去注释；字面量里的分号换掉，免得把一条日志语句截断
        String code = TOKEN.matcher(source).replaceAll(m -> m.group().startsWith("/") ? " "
                : Matcher.quoteReplacement(m.group().replace(';', ',')));
        code = INTERNAL.matcher(code).replaceAll(" ");
        List<String> found = new ArrayList<>();
        Matcher m = LITERAL.matcher(code);
        while (m.find()) {
            if (HAN.matcher(m.group()).find()) {
                found.add(m.group());
            }
        }
        return found;
    }

    @Test
    void userFacingTextComesFromCatalog() throws IOException {
        Map<String, List<String>> offenders = new TreeMap<>();
        List<String> unused = new ArrayList<>(ALLOWED.keySet());
        try (Stream<Path> files = Files.walk(ROOT)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                List<String> found = chineseLiterals(Files.readString(file));
                String name = ROOT.relativize(file).toString().replace('\\', '/');
                if (!found.isEmpty() && !unused.remove(name)) {
                    offenders.put(name, found);
                }
            }
        }
        assertThat(offenders).as("中文文字应放进 messages_*.properties").isEmpty();
        assertThat(unused).as("已没有中文字面量的文件应从 ALLOWED 移除").isEmpty();
    }

    @Test
    void scannerSkipsOnlyInternalText() {
        assertThat(chineseLiterals("// \"注释\"\nlog.info(\"日志；{}; 二\", x);\nthrow new IllegalStateException(\"内部\");"))
                .isEmpty();
        assertThat(chineseLiterals("@Tag(name = \"告警\")\nclass A { String s = \"界面文字\"; }"))
                .containsExactly("\"界面文字\"");
    }
}
