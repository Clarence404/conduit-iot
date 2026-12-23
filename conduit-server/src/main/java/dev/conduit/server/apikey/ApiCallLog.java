package dev.conduit.server.apikey;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/**
 * API 调用记录（表 api_call_log，V31，带 tenant_id，受租户拦截器过滤，随密钥级联删除）。
 * 不含查询串、请求体、响应体与任何头。
 */
@Data
@TableName("api_call_log")
public class ApiCallLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long apiKeyId;
    private String method;
    private String path;
    private Integer status;
    private Integer durationMs;
    private String clientIp;
    /** 调用时刻（应用时钟）。 */
    private Instant calledAt;
}
