package dev.conduit.server.device.imports;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.web.ApiException;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

/**
 * 设备 CSV 批量导入接口（/api/v1/device-imports，multipart/form-data）。不放在 /devices/ 下，避免与 /devices/{deviceKey}
 * 路由及权限网关的路径规则冲突。权限 device.manage 由 PermissionGateFilter 登记；业务逻辑在 {@link DeviceImportService}。
 */
@Tag(name = "设备导入")
@RestController
@RequestMapping("/api/v1/device-imports")
public class DeviceImportController {

    private final DeviceImportService service;

    public DeviceImportController(DeviceImportService service) {
        this.service = service;
    }

    /**
     * 预览或提交导入。字段：productKey（必填）、file（CSV，≤ 1 MiB）、dryRun（true / false，缺省 true）。
     * 预览返回 200 与 {@code ImportPreview}；提交返回 201 与 {@code ImportResult}（明文密钥只在这一次响应中出现）。
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Object> importDevices(@AuthenticationPrincipal AuthPrincipal actor,
                                                @RequestParam String productKey,
                                                @RequestParam("file") MultipartFile file,
                                                @RequestParam(defaultValue = "true") String dryRun) {
        boolean dry;
        if ("true".equalsIgnoreCase(dryRun)) {
            dry = true;
        } else if ("false".equalsIgnoreCase(dryRun)) {
            dry = false;
        } else {
            throw ApiException.legacyBadRequest("dryRun 只能是 true 或 false");
        }
        // 先看声明的大小，避免把超大文件读进内存（业务上限在服务内再判一次）
        if (file.getSize() > DeviceImportService.MAX_FILE_BYTES) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "CSV 文件不能超过 1 MiB", "FILE_TOO_LARGE");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw ApiException.legacyBadRequest("无法读取上传的文件");
        }
        Object result = service.importCsv(actor, productKey, bytes, dry);
        return ResponseEntity.status(dry ? HttpStatus.OK : HttpStatus.CREATED).body(result);
    }
}
