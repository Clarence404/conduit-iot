package dev.conduit.server.web;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 源码级检查（国际化 A）：逐文件扫描 {@code src/main/java}，保证 {@link ApiException} 只经带错误码的工厂创建，
 * 码 / 变体字面量合规且在中文目录中有文字；迁移期旧的文字型工厂只允许出现在 {@link #PENDING} 清单内的文件。
 */
class ApiExceptionUsageTest {

    private static final Path ROOT = Path.of("src/main/java/dev/conduit/server");
    private static final String SELF = "web/ApiException.java";

    /**
     * 仍使用 {@code ApiException.legacy…} 的文件（相对 {@code src/main/java/dev/conduit/server/}）。
     * 迁移完的文件必须从清单移除；全部迁完时清单为空（Task 8）。
     */
    static final Set<String> PENDING = Set.of(
            "alarm/AlarmAssigneeService.java",
            "alarm/AlarmController.java",
            "alarm/AlarmRuleController.java",
            "alarm/AlarmRuleService.java",
            "alarm/AlarmService.java",
            "alarm/AlarmWorkflowService.java",
            "alarm/RuleParams.java",
            "apikey/ApiKeyService.java",
            "auth/AuthController.java",
            "auth/DisplayNamePolicy.java",
            "auth/EmailPolicy.java",
            "auth/InvitationService.java",
            "auth/MeService.java",
            "auth/PasswordPolicy.java",
            "auth/SessionService.java",
            "auth/UserSessionRegistry.java",
            "auth/UsernamePolicy.java",
            "authorization/AuthorizationService.java",
            "authorization/PermissionGateFilter.java",
            "batch/BatchJobService.java",
            "batch/BatchRequestReader.java",
            "batch/BatchTargetResolver.java",
            "command/CommandParamValidator.java",
            "command/CommandService.java",
            "credential/CredentialRotationService.java",
            "dashboard/DashboardService.java",
            "dashboard/LayoutValidator.java",
            "device/DeviceAssignmentService.java",
            "device/DeviceFilter.java",
            "device/DeviceKeyPolicy.java",
            "device/DeviceService.java",
            "device/DeviceSort.java",
            "device/DeviceStats.java",
            "device/gateway/GatewayBindingService.java",
            "device/imports/DeviceCsvParser.java",
            "device/imports/DeviceImportController.java",
            "device/imports/DeviceImportService.java",
            "export/DeviceExporter.java",
            "export/ExportController.java",
            "export/ExportGate.java",
            "export/ExportSupport.java",
            "export/HistoryExporter.java",
            "metrics/InternalMetricsController.java",
            "mqttauth/MqttAuthController.java",
            "organization/OrganizationScopeResolver.java",
            "organization/OrganizationService.java",
            "organization/OrganizationTreeService.java",
            "ota/OtaDownloadController.java",
            "ota/OtaPackageService.java",
            "ota/OtaPackageStore.java",
            "ota/OtaUpgradeService.java",
            "platform/TenantAdminService.java",
            "product/ProductService.java",
            "replay/ReplayRequest.java",
            "replay/ReplayService.java",
            "report/ReportRequestReader.java",
            "report/ReportRunController.java",
            "report/ReportScheduleService.java",
            "report/ReportZones.java",
            "rules/runtime/RulesRuntimeController.java",
            "rules/runtime/RulesRuntimeService.java",
            "shadow/ShadowService.java",
            "telemetry/HistoryRequest.java",
            "telemetry/HistoryService.java",
            "telemetry/LatestBatchService.java",
            "tenant/TenantCodePolicy.java",
            "thingmodel/ImportMode.java",
            "thingmodel/ServiceDefinitionService.java",
            "thingmodel/ThingModelService.java",
            "user/UserService.java"
    );

    private static final Pattern LEGACY = Pattern.compile("ApiException\\s*\\.\\s*legacy\\w*\\s*\\(");
    private static final Pattern NEW_DIRECT = Pattern.compile("new\\s+ApiException\\s*\\(");
    private static final String STR = "\"([^\"\\\\]*)\"";
    /** 便捷工厂：{@code ApiException.badRequest("CODE"[, "variant"]}。 */
    private static final Pattern SHORTCUT = Pattern.compile(
            "ApiException\\s*\\.\\s*(?:badRequest|notFound|conflict|forbidden|unauthorized|unavailable)\\s*\\(\\s*"
                    + STR + "(?:\\s*,\\s*" + STR + ")?");
    /** {@code ApiException.of(HttpStatus.X, "CODE"[, "variant"]}。 */
    private static final Pattern OF = Pattern.compile(
            "ApiException\\s*\\.\\s*of\\s*\\(\\s*HttpStatus\\s*\\.\\s*\\w+\\s*,\\s*" + STR + "(?:\\s*,\\s*" + STR + ")?");
    /** {@code ApiException.recode(source, HttpStatus.X, "CODE")}：只校验码的格式（键沿用 source）。 */
    private static final Pattern RECODE = Pattern.compile(
            "ApiException\\s*\\.\\s*recode\\s*\\([^;]*?HttpStatus\\s*\\.\\s*\\w+\\s*,\\s*" + STR);
    private static final Pattern CODE_FORMAT = Pattern.compile("^[A-Z][A-Z0-9_]*$");
    private static final Pattern VARIANT_FORMAT = Pattern.compile("^[a-z][A-Za-z0-9]*$");

    private static Map<String, String> sources;

    @BeforeAll
    static void scan() throws IOException {
        sources = new TreeMap<>();
        try (Stream<Path> files = Files.walk(ROOT)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String rel = ROOT.relativize(p).toString().replace('\\', '/');
                sources.put(rel, Files.readString(p, StandardCharsets.UTF_8));
            }
        }
        assertThat(sources).containsKey(SELF);
    }

    @Test
    void noLegacyOutsideAllowlist() {
        List<String> offenders = new ArrayList<>();
        sources.forEach((file, text) -> {
            if (!file.equals(SELF) && LEGACY.matcher(text).find() && !PENDING.contains(file)) {
                offenders.add(file);
            }
        });
        assertThat(offenders).as("这些文件使用了旧的文字型 ApiException 工厂，须改用错误码").isEmpty();
    }

    @Test
    void noDirectConstruction() {
        List<String> offenders = new ArrayList<>();
        sources.forEach((file, text) -> {
            if (!file.equals(SELF) && NEW_DIRECT.matcher(text).find()) {
                offenders.add(file);
            }
        });
        assertThat(offenders).as("只能经工厂创建 ApiException").isEmpty();
    }

    @Test
    void noChineseCodeArgument() {
        List<String> offenders = new ArrayList<>();
        forEachLiteral((file, code, variant) -> {
            if (!CODE_FORMAT.matcher(code).matches()) {
                offenders.add(file + ": code \"" + code + "\"");
            }
            if (variant != null && !VARIANT_FORMAT.matcher(variant).matches()) {
                offenders.add(file + ": variant \"" + variant + "\"");
            }
        });
        sources.forEach((file, text) -> {
            Matcher m = RECODE.matcher(text);
            while (m.find()) {
                if (!CODE_FORMAT.matcher(m.group(1)).matches()) {
                    offenders.add(file + ": recode \"" + m.group(1) + "\"");
                }
            }
        });
        assertThat(offenders).isEmpty();
    }

    @Test
    void everyLiteralCodeHasText() {
        Map<String, String> zh = MessageCatalogTest.load("messages_zh_CN.properties");
        List<String> missing = new ArrayList<>();
        forEachLiteral((file, code, variant) -> {
            String key = "error." + code + (variant == null ? "" : "." + variant);
            if (!zh.containsKey(key)) {
                missing.add(file + ": " + key);
            }
        });
        assertThat(missing).as("目录中缺少这些键").isEmpty();
    }

    @Test
    void pendingListHasNoStaleEntries() {
        List<String> stale = new ArrayList<>();
        for (String file : PENDING) {
            String text = sources.get(file);
            if (text == null || !LEGACY.matcher(text).find()) {
                stale.add(file);
            }
        }
        assertThat(stale).as("清单中的文件已不存在或已迁移完，须从 PENDING 移除").isEmpty();
    }

    private interface LiteralVisitor {
        void visit(String file, String code, String variant);
    }

    private static void forEachLiteral(LiteralVisitor visitor) {
        sources.forEach((file, text) -> {
            if (file.equals(SELF)) {
                return;
            }
            for (Pattern p : List.of(SHORTCUT, OF)) {
                Matcher m = p.matcher(text);
                while (m.find()) {
                    visitor.visit(file, m.group(1), m.group(2));
                }
            }
        });
    }
}
