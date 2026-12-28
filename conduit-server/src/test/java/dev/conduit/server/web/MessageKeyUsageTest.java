package dev.conduit.server.web;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 源码级检查（国际化 A）：扫描 {@code src/main/java}，保证代码里写死的目录键都在错误目录中有文字，
 * 补足 {@link ApiExceptionUsageTest}（只管 {@code ApiException} 工厂）覆盖不到的地方：
 * <ul>
 *   <li>字面量键 {@code "error.…"} / {@code "message.…"}（如导入行错误 {@code message.import.*}）；</li>
 *   <li>前缀 + 变体拼出的键：物模型 {@code PropertyRules.message("v")} → {@code message.thingModel.v}，服务参数
 *       （{@code ServiceRules.checkParam} 与 {@code PropertyRules.checkConstraints} / {@code checkEnumItems} 的变体；
 *       {@code checkParam} 的说明只经 {@code forParam} 输出，不要求 thingModel 键）→ {@code message.serviceParam.v}，指令 / 期望值 {@code Subject.message("v", …)} → {@code message.paramValue.v}
 *       与 {@code message.desiredValue.v}（{@code subject.message} 两种主语都要有，{@code Subject.PARAM.message} 只要前者）；</li>
 *   <li>过滤器层 {@code problems.write(…, HttpStatus.X, "CODE"[, "variant"])}（码也可为同文件的字符串常量）与
 *       {@code messages.problem(HttpStatus.X, "CODE", "variant" | null, …)} 的字面量码；</li>
 *   <li>Bean Validation 注解里的 {@code {validation.…}}，以及内建约束注解必须带 {@code {validation.…}} 消息
 *       （否则文字来自 Hibernate 自带消息包，按 JVM 缺省语言回落，英文请求可能拿到中文）。</li>
 * </ul>
 * 中文目录有即可（英文目录由 {@link MessageCatalogTest#sameKeys()} 保证键集合一致），这里两份都查一遍。
 */
class MessageKeyUsageTest {

    private static final Path ROOT = Path.of("src/main/java/dev/conduit/server");
    private static final String STR = "\"([^\"\\\\]*)\"";

    /** mail.smtp.* 是发信组件自己的设置名，不是文案键 */
    private static final Pattern LITERAL_KEY = Pattern.compile("\"((?:error|message|mail(?!\\.smtp\\.)|csv|summary|openapi)\\.[A-Za-z0-9_.]*[A-Za-z0-9_])\"");
    private static final Pattern PROPERTY_MESSAGE = Pattern.compile("(?<![\\w.])(?:PropertyRules\\s*\\.\\s*)?message\\s*\\(\\s*" + STR);
    private static final Pattern SUBJECT_MESSAGE = Pattern.compile("(Subject\\s*\\.\\s*PARAM|subject)\\s*\\.\\s*message\\s*\\(\\s*" + STR);
    private static final Pattern PROBLEM_WRITE = Pattern.compile(
            "problems\\s*\\.\\s*write\\s*\\([^;]*?HttpStatus\\s*\\.\\s*\\w+\\s*,\\s*(?:" + STR + "|([A-Z_]+))"
                    + "(?:\\s*,\\s*" + STR + ")?");
    private static final Pattern MESSAGES_PROBLEM = Pattern.compile(
            "messages\\s*\\.\\s*problem\\s*\\(\\s*HttpStatus\\s*\\.\\s*\\w+\\s*,\\s*" + STR + "\\s*,\\s*(?:null|" + STR + ")");
    private static final Pattern VALIDATION_KEY = Pattern.compile("\"\\{(validation\\.[A-Za-z0-9_.]+)}\"");
    /** 内建约束注解（项目用到的全部种类）；带 message = "{validation.…}" 才算合规 */
    private static final Pattern CONSTRAINT = Pattern.compile(
            "@(NotBlank|NotNull|NotEmpty|Min|Max|Size|Pattern|Email|Positive|PositiveOrZero|Negative|NegativeOrZero"
                    + "|DecimalMin|DecimalMax|Digits|AssertTrue|AssertFalse|Past|PastOrPresent|Future|FutureOrPresent)"
                    + "\\b(\\([^)]*\\))?");

    private static Map<String, String> sources;
    private static Properties zh;
    private static Properties en;

    @BeforeAll
    static void load() throws IOException {
        sources = new TreeMap<>();
        try (Stream<Path> files = Files.walk(ROOT)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                sources.put(ROOT.relativize(p).toString().replace('\\', '/'), Files.readString(p, StandardCharsets.UTF_8));
            }
        }
        zh = catalog("messages_zh_CN.properties");
        en = catalog("messages_en.properties");
    }

    private static Properties catalog(String name) throws IOException {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(Path.of("src/main/resources/i18n", name), StandardCharsets.UTF_8)) {
            p.load(r);
        }
        return p;
    }

    /** 收集代码里用到的全部键（键 → 第一次出现的文件），供各测试断言。 */
    private static Map<String, String> usedKeys() {
        Map<String, String> keys = new TreeMap<>();
        sources.forEach((file, text) -> {
            String code = stripComments(text);
            Matcher m = LITERAL_KEY.matcher(code);
            while (m.find()) {
                if (!m.group(1).equals("error.HTTP_ERROR")) { // ErrorMessages 内部拼接的兜底键，见下方单独断言
                    keys.putIfAbsent(m.group(1), file);
                }
            }
            m = SUBJECT_MESSAGE.matcher(code);
            while (m.find()) {
                keys.putIfAbsent("message.paramValue." + m.group(2), file);
                if (m.group(1).equals("subject")) {
                    keys.putIfAbsent("message.desiredValue." + m.group(2), file);
                }
            }
            if (file.startsWith("thingmodel/")) {
                // ServiceRules.checkParam 的说明全部经 forParam 换成 message.serviceParam.*（下面单独收集），不要求 thingModel 键
                int param = file.equals("thingmodel/ServiceRules.java") ? code.indexOf("List<LocalizedMessage> checkParam(") : -1;
                m = PROPERTY_MESSAGE.matcher(param > 0 ? code.substring(0, param) : code);
                while (m.find()) {
                    keys.putIfAbsent("message.thingModel." + m.group(1), file);
                }
            }
            m = PROBLEM_WRITE.matcher(code);
            while (m.find()) {
                String c = m.group(1) != null ? m.group(1) : constant(code, m.group(2));
                assertThat(c).as(file + " 的 problems.write 码常量 " + m.group(2) + " 未找到").isNotNull();
                keys.putIfAbsent(m.group(3) != null ? "error." + c + "." + m.group(3) : "error." + c, file);
            }
            m = MESSAGES_PROBLEM.matcher(code);
            while (m.find()) {
                keys.putIfAbsent(m.group(2) != null ? "error." + m.group(1) + "." + m.group(2) : "error." + m.group(1), file);
            }
            m = VALIDATION_KEY.matcher(code);
            while (m.find()) {
                keys.putIfAbsent(m.group(1), file);
            }
        });
        // 服务参数：checkConstraints / checkEnumItems 与 ServiceRules.checkParam 的变体都会换成 message.serviceParam.<变体>
        String property = stripComments(sources.get("thingmodel/PropertyRules.java"));
        String service = stripComments(sources.get("thingmodel/ServiceRules.java"));
        int from = property.indexOf("checkConstraints(");
        int to = property.indexOf("static Long integerValue");
        assertThat(from).isPositive();
        assertThat(to).isGreaterThan(from);
        int param = service.indexOf("List<LocalizedMessage> checkParam(");
        assertThat(param).isPositive();
        for (String body : new String[] {property.substring(from, to), service.substring(param)}) {
            Matcher m = PROPERTY_MESSAGE.matcher(body);
            while (m.find()) {
                keys.putIfAbsent("message.serviceParam." + m.group(1), "thingmodel/ServiceRules.java");
            }
        }
        return keys;
    }

    /** 同文件中 {@code String NAME = "VALUE"} 常量的值，没有时为 null。 */
    private static String constant(String code, String name) {
        Matcher m = Pattern.compile("String\\s+" + name + "\\s*=\\s*" + STR).matcher(code);
        return m.find() ? m.group(1) : null;
    }

    /** 去掉块注释与行注释（注释里的示例键不算使用）；字符串里不含注释记号，简单处理即可。 */
    private static String stripComments(String text) {
        return text.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)^\\s*//.*$", "");
    }

    @Test
    void scannerFindsKnownCallSites() {
        Map<String, String> keys = usedKeys();
        assertThat(keys).containsKeys(
                "message.import.keyFormat",
                "message.thingModel.identifierFormat",
                "message.serviceParam.decimalsRange",
                "message.serviceParam.identifierFormat",
                "message.paramValue.required",
                "message.desiredValue.min",
                "error.API_KEY_INVALID",
                "error.PASSWORD_CHANGE_REQUIRED",
                "error.UNAUTHENTICATED",
                "error.CONFLICT.integrity",
                "error.FILE_TOO_LARGE.multipart",
                "error.INTERNAL_ERROR",
                "validation.notBlank",
                "validation.min1");
        assertThat(keys).doesNotContainKey("message.desiredValue.undefined");
    }

    @Test
    void everyUsedKeyInBothCatalogs() {
        Set<String> missingZh = new TreeSet<>();
        Set<String> missingEn = new TreeSet<>();
        usedKeys().forEach((key, file) -> {
            if (!zh.containsKey(key)) {
                missingZh.add(key + " (" + file + ")");
            }
            if (!en.containsKey(key)) {
                missingEn.add(key + " (" + file + ")");
            }
        });
        assertThat(missingZh).as("中文目录缺这些键").isEmpty();
        assertThat(missingEn).as("英文目录缺这些键").isEmpty();
        assertThat(zh).containsKey("error.HTTP_ERROR");
    }

    @Test
    void constraintAnnotationsUseCatalogMessages() {
        Set<String> offenders = new TreeSet<>();
        sources.forEach((file, text) -> {
            Matcher m = CONSTRAINT.matcher(stripComments(text));
            while (m.find()) {
                String args = m.group(2);
                if (args == null || !args.contains("message = \"{validation.")) {
                    offenders.add(file + ": " + m.group());
                }
            }
        });
        assertThat(offenders).as("内建约束注解须带 message = \"{validation.…}\"（目录文字，不依赖 JVM 缺省语言）").isEmpty();
    }
}
