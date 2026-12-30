package dev.conduit.server.collector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;

import java.io.IOException;

/**
 * 采集程序发来的一条报文（{@code up/collector}，V1.1-B）。
 *
 * @param method  GET 取配置（body 的 version 为它现有的版本）、STATUS 报告读取情况、READ_RESULT 试读结果
 * @param body    原始内容；内容由现场程序给出，使用时逐个字段取，不整段信任
 */
public record CollectorMessage(Method method, JsonNode body) {

    /** 报文种类。 */
    public enum Method {
        GET, STATUS, READ_RESULT
    }

    static final int MAX_BYTES = 256 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 解析。
     *
     * @throws DecodeException INVALID_COLLECTOR
     */
    public static CollectorMessage parse(byte[] payload) {
        if (payload.length > MAX_BYTES) {
            throw new DecodeException(DeadReason.INVALID_COLLECTOR, "too large");
        }
        JsonNode body;
        try {
            body = JSON.readTree(payload);
        } catch (IOException e) {
            throw new DecodeException(DeadReason.INVALID_COLLECTOR, "not JSON");
        }
        String method = body == null ? "" : body.path("method").asText();
        return switch (method) {
            case "get" -> new CollectorMessage(Method.GET, body);
            case "status" -> new CollectorMessage(Method.STATUS, body);
            case "readResult" -> new CollectorMessage(Method.READ_RESULT, body);
            default -> throw new DecodeException(DeadReason.INVALID_COLLECTOR, "unknown method");
        };
    }
}
