package dev.conduit.server.ota;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.ota.OtaDtos.PackageView;
import dev.conduit.server.ota.OtaDtos.UploadRequest;
import dev.conduit.server.web.PageView;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 固件包 REST 接口（/api/v1/products/{productKey}/firmware，V0.4-C spec 第 3 节）：查看需要 product.read，
 * 上传与删除需要 product.manage（由 PermissionGateFilter 登记）；业务逻辑在 {@link OtaPackageService}。
 * 上传的 multipart 上限见 application.yml（65 MB / 66 MB），业务上限 {@code conduit.ota.max-package-bytes} 由服务判断。
 */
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

    /** 分页列出产品的固件包，按上传时间倒序。 */
    @GetMapping
    public PageView<PackageView> list(@PathVariable String productKey,
                                      @RequestParam(defaultValue = "1") @Min(1) int page,
                                      @RequestParam(defaultValue = "10") @Min(1) @Max(100) int size) {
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
