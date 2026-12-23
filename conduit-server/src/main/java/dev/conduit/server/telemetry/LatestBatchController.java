package dev.conduit.server.telemetry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.telemetry.LatestBatchDtos.LatestBatchRequest;
import dev.conduit.server.telemetry.LatestBatchDtos.LatestBatchView;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 多设备最新值接口（V0.6-A spec 4.1）：{@code POST /api/v1/telemetry/latest/batch}。
 * 是 POST 但不写数据：网关登记 {@code telemetry.latest.read} 并按读请求处理（read-only 授权模式照常放行），
 * shadow 模式下租户管理员与只读成员都可调用（SecurityConfig 单独一条规则）。业务逻辑见 {@link LatestBatchService}。
 */
@Tag(name = "遥测")
@RestController
public class LatestBatchController {

    private final LatestBatchService service;
    private final ObjectMapper json;

    public LatestBatchController(LatestBatchService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    /**
     * 读取多台设备的最新值。请求体严格读取：顶层与条目中未声明的字段 400 UNKNOWN_FIELD（拼错的 properties 不能被当作空）。
     */
    @PostMapping("/api/v1/telemetry/latest/batch")
    public LatestBatchView batch(@RequestBody(required = false) JsonNode body) {
        return service.read(BatchRequestReader.read(json, body, LatestBatchRequest.class));
    }
}
