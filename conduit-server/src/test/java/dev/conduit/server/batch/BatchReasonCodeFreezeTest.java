package dev.conduit.server.batch;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 源码级冻结（国际化 A Review Focus 2）：批量任务按码分支只认 {@link BatchJobRound#LEGACY_REASON_CODES}（基线 dfdb580 已有的码），
 * 这些码在批量调用路径上的每一处使用（文件、码、变体）都冻结在 {@link #FROZEN} 中。
 * <p>为什么：国际化 A 之后每个异常都带码，若有人在批量调用路径上新抛一个集合内的码（例如把某个原本无码的校验改成
 * {@code INVALID_REQUEST}），明细原因与 {@code INVALID_PAYLOAD} 会随之改变，而单元测试只覆盖已知的抛出点。新增或删除一处都要
 * 先确认对明细原因（{@code BatchJobRound.payloadReason} / {@code rejectedByCall}）与批量创建接口的影响，再更新本清单。
 * <p>扫描范围（批量任务调用的 A1 / A2 / 轮换 / 升级逻辑与载荷校验）：{@code CommandService}（不含指令列表接口 {@code list}）、
 * {@code CommandParamValidator}、{@code ShadowService}、{@code DesiredValueValidator}、{@code CredentialRotationService}、
 * {@code OtaUpgradeService}、{@code OtaPackageService.packageNotFound}、{@code BatchRequestReader}、
 * {@code BatchJobService.normalizePayload}。
 */
class BatchReasonCodeFreezeTest {

    private static final Path ROOT = Path.of("src/main/java/dev/conduit/server");

    /** 扫描区域：文件 → 方法名（空串 = 整个文件；以「!」开头 = 整个文件去掉该方法）。 */
    private static final Map<String, String> REGIONS = Map.of(
            "command/CommandService.java", "!list",
            "command/CommandParamValidator.java", "",
            "shadow/ShadowService.java", "",
            "shadow/DesiredValueValidator.java", "",
            "credential/CredentialRotationService.java", "",
            "ota/OtaUpgradeService.java", "",
            "ota/OtaPackageService.java", "packageNotFound",
            "batch/BatchRequestReader.java", "",
            "batch/BatchJobService.java", "normalizePayload");

    /**
     * 当前全部使用：{@code 文件|码|变体}。变体：字面量原样、{@code -} 为无变体或 null、{@code <expr>} 为非字面量表达式、
     * {@code <literal>} 为不在 ApiException 工厂调用首参的字面量（常量、三元表达式等）。按字典序排列，重复的使用各占一行。
     */
    private static final List<String> FROZEN = List.of(
            "batch/BatchJobService.java|INVALID_PAYLOAD|<literal>",
            "batch/BatchJobService.java|INVALID_PAYLOAD|desiredClear",
            "batch/BatchJobService.java|INVALID_PAYLOAD|packageRequired",
            "batch/BatchJobService.java|INVALID_PAYLOAD|rotateNoPayload",
            "batch/BatchJobService.java|INVALID_PAYLOAD|upgradeTimeout",
            "batch/BatchJobService.java|PACKAGE_NOT_FOUND|batch",
            "batch/BatchRequestReader.java|INVALID_REQUEST|bodyNotObject",
            "batch/BatchRequestReader.java|INVALID_REQUEST|fieldNotObject",
            "batch/BatchRequestReader.java|INVALID_REQUEST|fieldTypeMismatch",
            "batch/BatchRequestReader.java|UNKNOWN_FIELD|-",
            "command/CommandService.java|COMMAND_DISPATCH_UNCERTAIN|-",
            "command/CommandService.java|DEVICE_DISABLED|command",
            "command/CommandService.java|DEVICE_HTTP_ONLY|-",
            "command/CommandService.java|DEVICE_OFFLINE|command",
            "command/CommandService.java|DEVICE_RETIRED|command",
            "command/CommandService.java|SERVICE_NOT_FOUND|named",
            "command/CommandService.java|TOO_MANY_PENDING|-",
            "credential/CredentialRotationService.java|CREDENTIAL_DISPATCH_FAILED|-",
            "credential/CredentialRotationService.java|DEVICE_DISABLED|rotate",
            "credential/CredentialRotationService.java|DEVICE_HTTP_ONLY|-",
            "credential/CredentialRotationService.java|DEVICE_OFFLINE|rotate",
            "credential/CredentialRotationService.java|DEVICE_RETIRED|rotate",
            "credential/CredentialRotationService.java|ROTATION_STATE_CONFLICT|-",
            "credential/CredentialRotationService.java|ROTATION_STATE_CONFLICT|-",
            "credential/CredentialRotationService.java|SUB_DEVICE_VIA_GATEWAY|-",
            "ota/OtaPackageService.java|PACKAGE_NOT_FOUND|-",
            "ota/OtaUpgradeService.java|ALREADY_AT_VERSION|-",
            "ota/OtaUpgradeService.java|DEVICE_DISABLED|upgrade",
            "ota/OtaUpgradeService.java|DEVICE_HTTP_ONLY|-",
            "ota/OtaUpgradeService.java|DEVICE_OFFLINE|upgrade",
            "ota/OtaUpgradeService.java|DEVICE_RETIRED|upgrade",
            "ota/OtaUpgradeService.java|INVALID_REQUEST|upgradePackageRequired",
            "ota/OtaUpgradeService.java|INVALID_REQUEST|upgradeTimeout",
            "ota/OtaUpgradeService.java|OTA_DISPATCH_FAILED|-",
            "ota/OtaUpgradeService.java|OTA_NOT_CONFIGURED|upgrade",
            "ota/OtaUpgradeService.java|SUB_DEVICE_VIA_GATEWAY|-",
            "ota/OtaUpgradeService.java|UPGRADE_STATE_CONFLICT|-",
            "shadow/ShadowService.java|DEVICE_DISABLED|desired",
            "shadow/ShadowService.java|DEVICE_RETIRED|desired",
            "shadow/ShadowService.java|PROPERTY_NOT_WRITABLE|-",
            "shadow/ShadowService.java|SHADOW_EMPTY|-",
            "shadow/ShadowService.java|SHADOW_TOO_LARGE|bytes",
            "shadow/ShadowService.java|SHADOW_TOO_LARGE|properties",
            "shadow/ShadowService.java|SHADOW_VERSION_CONFLICT|-",
            "shadow/ShadowService.java|TOO_MANY_PROPERTIES|perChange"
    );

    private static final Pattern FACTORY = Pattern.compile(
            "ApiException\\s*\\.\\s*(?:of|badRequest|notFound|conflict|forbidden|unauthorized|unavailable|badRequestJoined)"
                    + "\\s*\\(\\s*(?:HttpStatus\\s*\\.\\s*\\w+\\s*,\\s*)?\"([A-Z][A-Z0-9_]*)\""
                    + "(?:\\s*,\\s*(?:\"([^\"]*)\"|(null)\\b|([^,)\\s][^,)]*)))?");
    private static final Pattern LITERAL = Pattern.compile("\"([A-Z][A-Z0-9_]*)\"");

    @Test
    void reasonCodeUsesOnBatchPathsAreFrozen() throws IOException {
        assertThat(scan()).as("批量调用路径上 LEGACY_REASON_CODES 的使用变了：确认对明细原因的影响后更新 FROZEN")
                .isEqualTo(FROZEN);
    }

    @Test
    void scannedRegionsExist() throws IOException {
        for (Map.Entry<String, String> e : REGIONS.entrySet()) {
            String text = Files.readString(ROOT.resolve(e.getKey()), StandardCharsets.UTF_8);
            String method = e.getValue();
            if (!method.isEmpty()) {
                assertThat(methodRange(text, method.startsWith("!") ? method.substring(1) : method))
                        .as(e.getKey() + " 中找不到方法 " + method).isNotNull();
            }
        }
    }

    static List<String> scan() throws IOException {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : REGIONS.entrySet()) {
            String file = e.getKey();
            String text = region(Files.readString(ROOT.resolve(file), StandardCharsets.UTF_8), e.getValue());
            List<int[]> factoryCodes = new ArrayList<>();
            Matcher m = FACTORY.matcher(text);
            while (m.find()) {
                String code = m.group(1);
                factoryCodes.add(new int[] {m.start(1)});
                if (BatchJobRound.LEGACY_REASON_CODES.contains(code)) {
                    String variant = m.group(2) != null ? m.group(2) : m.group(4) != null ? "<expr>" : "-";
                    out.add(file + "|" + code + "|" + variant);
                }
            }
            Matcher lit = LITERAL.matcher(text);
            while (lit.find()) {
                int at = lit.start(1);
                boolean inFactory = factoryCodes.stream().anyMatch(p -> p[0] == at);
                if (!inFactory && BatchJobRound.LEGACY_REASON_CODES.contains(lit.group(1))) {
                    out.add(file + "|" + lit.group(1) + "|<literal>");
                }
            }
        }
        out.sort(null);
        return out;
    }

    /** 按规则取扫描区域。 */
    private static String region(String text, String method) {
        if (method.isEmpty()) {
            return text;
        }
        boolean exclude = method.startsWith("!");
        int[] range = methodRange(text, exclude ? method.substring(1) : method);
        if (range == null) {
            throw new IllegalStateException("找不到方法 " + method);
        }
        return exclude ? text.substring(0, range[0]) + text.substring(range[1]) : text.substring(range[0], range[1]);
    }

    /** 方法声明起点到方法体右花括号之后；跳过字符串与字符字面量中的花括号。 */
    private static int[] methodRange(String text, String name) {
        Matcher decl = Pattern.compile("(?m)^\\s*(?:[\\w<>\\[\\],.? ]+\\s+)" + Pattern.quote(name) + "\\s*\\([^;{]*\\)[^;{]*\\{")
                .matcher(text);
        if (!decl.find()) {
            return null;
        }
        int depth = 0;
        for (int i = decl.end() - 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuoted(text, i, c);
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return new int[] {decl.start(), i + 1};
            }
        }
        return null;
    }

    private static int skipQuoted(String text, int start, char quote) {
        for (int i = start + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == quote) {
                return i;
            }
        }
        return text.length();
    }
}
