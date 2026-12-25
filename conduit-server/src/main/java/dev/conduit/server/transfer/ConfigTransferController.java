package dev.conduit.server.transfer;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.apikey.ApiKeyTokens;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.export.ExportSupport;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.transfer.ConfigTransferDtos.ImportRequest;
import dev.conduit.server.transfer.ConfigTransferDtos.ImportResult;
import dev.conduit.server.transfer.ConfigTransferDtos.Mode;
import dev.conduit.server.web.ApiException;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

/**
 * 配置导入导出（V0.7-C，/api/v1/config-export 与 /api/v1/config-import）。要求租户级 {@code config.transfer}，另须对所选内容有
 * 查看（导出）或管理（导入）权限。API 密钥可用（只读密钥能导出与预览），但不能带角色。
 */
@Tag(name = "配置导入导出")
@RestController
@RequestMapping("/api/v1")
public class ConfigTransferController {

    private static final Logger log = LoggerFactory.getLogger(ConfigTransferController.class);
    /** 请求体上限：文件 10 MB 加上请求的其他字段。 */
    static final int MAX_BYTES = 10 * 1024 * 1024 + 4096;
    /** 一个文件最多带多少项：逐项在一个事务里执行，再多会超过网关的等待时间。 */
    static final int MAX_ITEMS = 3000;
    /** JSON 记号数上限：10 MB 的 [[],[],…] 建成对象要几百 MB，建树之前先数。正常的 3,000 项远不到这个数。 */
    static final int MAX_TOKENS = 500_000;
    /**
     * 每台 server 同时处理的预览与导入数。每个都占一个数据库连接直到做完，不限制会耗尽连接池、连累登录与规则引擎；
     * 不排队，满了立即 429。
     */
    static final int MAX_CONCURRENT = 2;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final ConfigExporter exporter;
    private final ConfigImporter importer;
    private final TenantMapper tenants;
    private final ObjectMapper json;
    private final Clock clock;
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT);

    ConfigTransferController(ConfigExporter exporter, ConfigImporter importer, TenantMapper tenants,
                             ObjectMapper json, Clock clock) {
        this.exporter = exporter;
        this.importer = importer;
        this.tenants = tenants;
        this.json = json;
        this.clock = clock;
    }

    /**
     * 导出为 JSON 文件。
     *
     * @param sections 逗号分隔的 {@link ConfigSection}，缺省全部
     * @param products 逗号分隔的产品 Key：只带这些产品和它们的规则，缺省全部
     */
    @GetMapping("/config-export")
    public ResponseEntity<byte[]> export(@AuthenticationPrincipal AuthPrincipal actor, HttpServletRequest request,
                                         @RequestParam(required = false) String sections,
                                         @RequestParam(required = false) String products) throws IOException {
        boolean apiKey = apiKey(request);
        Set<ConfigSection> selected = ConfigSection.parse(sections, apiKey);
        ConfigSection.require(selected, false, apiKey);
        Set<String> keys = products == null || products.isBlank() ? Set.of()
                : Arrays.stream(products.split(",")).map(String::strip).collect(Collectors.toSet());
        ConfigFile file = exporter.read(selected, keys);
        String name = "conduit-config-" + tenants.selectById(TenantContext.require()).getCode() + "-"
                + LocalDateTime.now(clock).format(STAMP) + ".json";
        log.info("Config exported: tenant={} sections={} items={} operator={}", TenantContext.require(), selected,
                file.size(), actor.username());
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION, ExportSupport.contentDisposition(name))
                .body(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(file));
    }

    /** 预览：返回每一项会怎样处理，不留下任何改动。 */
    @PostMapping("/config-import/preview")
    public ImportResult preview(@AuthenticationPrincipal AuthPrincipal actor, HttpServletRequest request)
            throws IOException {
        return run(actor, request, false);
    }

    /** 导入：须带预览返回的 digest，结果与预览不同时 409，不做任何改动。 */
    @PostMapping("/config-import")
    public ImportResult apply(@AuthenticationPrincipal AuthPrincipal actor, HttpServletRequest request)
            throws IOException {
        return run(actor, request, true);
    }

    private ImportResult run(AuthPrincipal actor, HttpServletRequest request, boolean commit) throws IOException {
        // 读请求体之前就占名额：大文件本身也占内存
        if (!slots.tryAcquire()) {
            throw ApiException.of(HttpStatus.TOO_MANY_REQUESTS, "CONFIG_IMPORT_BUSY");
        }
        try {
            return execute(actor, request, commit);
        } finally {
            slots.release();
        }
    }

    private ImportResult execute(AuthPrincipal actor, HttpServletRequest request, boolean commit) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (body.length > MAX_BYTES) {
            throw ApiException.badRequest("FILE_TOO_LARGE", "config");
        }
        JsonNode node;
        try {
            requireReasonable(body);
            node = json.readTree(body);
        } catch (JsonProcessingException e) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyUnreadable");
        }
        ImportRequest r = BatchRequestReader.read(json, node, ImportRequest.class);
        if (r == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty");
        }
        Mode mode;
        try {
            mode = r.mode() == null ? Mode.KEEP : Mode.valueOf(r.mode());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_REQUEST", "configMode");
        }
        if (commit && (r.digest() == null || r.digest().isBlank())) {
            throw ApiException.badRequest("INVALID_REQUEST", "configDigest");
        }
        ConfigFile file = file(r.file());
        ConfigSection.require(ConfigSection.of(file), true, apiKey(request));
        return importer.run(actor, file, mode, Boolean.TRUE.equals(r.enableRules()), commit ? r.digest() : null);
    }

    private void requireReasonable(byte[] body) throws IOException {
        try (JsonParser parser = json.getFactory().createParser(body)) {
            for (int n = 0; parser.nextToken() != null; n++) {
                if (n >= MAX_TOKENS) {
                    throw ApiException.badRequest("CONFIG_FILE_INVALID", "tooComplex");
                }
            }
        }
    }

    /** 先认格式与版本再严格读取：新版本的文件可能有这里不认识的字段，应提示升级而不是「未知字段」。 */
    private ConfigFile file(JsonNode node) {
        if (node == null || !node.isObject() || !ConfigFile.FORMAT.equals(node.path("format").asText())
                || !node.path("version").isInt() || node.path("version").asInt() < 1) {
            throw ApiException.badRequest("CONFIG_FILE_INVALID", "format");
        }
        if (node.path("version").asInt() > ConfigFile.VERSION) {
            throw ApiException.badRequest("CONFIG_VERSION_UNSUPPORTED", null, node.path("version").asInt(),
                    ConfigFile.VERSION);
        }
        ConfigFile file = BatchRequestReader.read(json, node, ConfigFile.class);
        if (file.size() > MAX_ITEMS) {
            throw ApiException.badRequest("CONFIG_FILE_INVALID", "tooManyItems", file.size(), MAX_ITEMS);
        }
        return file;
    }

    private static boolean apiKey(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        return header != null && header.startsWith("Bearer " + ApiKeyTokens.PREFIX);
    }
}
