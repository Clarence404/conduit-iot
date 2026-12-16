package dev.conduit.server.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.web.ApiException;

/**
 * 仪表盘请求体的严格读取（V0.6-A spec 5.4）：顶层与 {@code scope} 内只允许 record 声明的字段，未声明字段 400
 * {@code UNKNOWN_FIELD}，类型不符 400 {@code INVALID_REQUEST}。
 * <p>为什么：全局 ObjectMapper 忽略未知字段，{@code scope} 拼错（如 {@code {"project":"p1"}}）会静默变成全租户范围，
 * {@code layuot} 拼错会把布局清成空板。规则与批量任务相同，直接复用 {@link BatchRequestReader} 的白名单检查；
 * {@code layout}（{@link JsonNode}）不在此检查，由 {@link LayoutValidator} 严格校验。
 */
public final class DashboardRequestReader {

    private DashboardRequestReader() {
    }

    /**
     * 检查字段白名单后把请求体转成给定 record。
     *
     * @param body 请求体；缺失或 JSON null 返回 null，由调用方决定是否允许（复制允许空请求体）
     * @throws ApiException 400 请求体不是对象、含未知字段或字段类型不符
     */
    public static <T extends Record> T read(ObjectMapper json, JsonNode body, Class<T> type) {
        return BatchRequestReader.read(json, body, type);
    }
}
