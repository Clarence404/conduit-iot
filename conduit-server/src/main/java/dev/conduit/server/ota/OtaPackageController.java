package dev.conduit.server.ota;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.ota.OtaDtos.CreateRequest;
import dev.conduit.server.ota.OtaDtos.PackageView;
import dev.conduit.server.ota.OtaDtos.StagingView;
import dev.conduit.server.ota.OtaDtos.UploadRequest;
import dev.conduit.server.web.PageView;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 固件包 REST 接口（/api/v1/products/{productKey}/firmware，V0.4-C spec 第 3 节）：查看需要 product.read，
 * 上传、暂存、保存与删除需要 product.manage（由 PermissionGateFilter 登记）；业务逻辑在 {@link OtaPackageService}。
 * 选中即上传：{@code POST /staging} 只收文件，{@code POST}（JSON）保存元数据；原有一次性 multipart {@code POST} 保留。
 * 上传的 multipart 上限见 application.yml（65 MB / 66 MB），业务上限 {@code conduit.ota.max-package-bytes} 由服务判断。
 */
@Tag(name = "产品")
@RestController
@RequestMapping("/api/v1/products/{productKey}/firmware")
public class OtaPackageController {

    private final OtaPackageService service;

    public OtaPackageController(OtaPackageService service) {
        this.service = service;
    }

    /**
     * 上传固件包，返回 201 与包视图。字段：version（必填）、file（必填）、sha256 / sign / signAlg / description（可选）。
     * 错误码见 {@link OtaPackageService#upload}；字段全部可选绑定，缺失由服务返回中文的 400 INVALID_REQUEST。
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public PackageView upload(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String productKey,
                              @RequestParam(required = false) String version,
                              @RequestParam(value = "file", required = false) MultipartFile file,
                              @RequestParam(required = false) String sha256,
                              @RequestParam(required = false) String sign,
                              @RequestParam(required = false) String signAlg,
                              @RequestParam(required = false) String description) {
        return service.upload(actor, productKey, new UploadRequest(version, sha256, sign, signAlg, description), file);
    }

    /**
     * 选中文件即上传：只收文件，建暂存包，返回 201 与暂存视图（id、文件名、大小、SHA-256）。错误码见
     * {@link OtaPackageService#stage}。
     */
    @PostMapping(path = "/staging", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public StagingView stage(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String productKey,
                             @RequestParam(value = "file", required = false) MultipartFile file) {
        return service.stage(actor, productKey, file);
    }

    /** 删除暂存包，成功 204；不存在或已保存 404 STAGING_NOT_FOUND。 */
    @DeleteMapping("/staging/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void discardStaging(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String productKey,
                               @PathVariable long id) {
        service.discardStaging(actor, productKey, id);
    }

    /** 把暂存包保存为正式包（JSON），返回 201 与包视图。错误码见 {@link OtaPackageService#create}。 */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public PackageView create(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String productKey,
                              @RequestBody(required = false) CreateRequest body) {
        return service.create(actor, productKey, body);
    }

    /** 分页列出产品的固件包，按上传时间倒序。 */
    @GetMapping
    public PageView<PackageView> list(@PathVariable String productKey,
                                      @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                      @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(productKey, page, size);
    }

    /** 删除固件包，成功 204；被进行中的升级引用 409 PACKAGE_IN_USE。 */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String productKey,
                       @PathVariable long id) {
        service.delete(actor, productKey, id);
    }
}
