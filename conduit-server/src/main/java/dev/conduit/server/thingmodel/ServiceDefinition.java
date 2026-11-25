package dev.conduit.server.thingmodel;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;
import java.util.List;

/** 产品服务定义（表 product_service，带 tenant_id）：可被平台调用的命令及其输入参数。说明列可清空，使用 ALWAYS 更新策略。 */
@Data
@TableName(value = "product_service", autoResultMap = true)
public class ServiceDefinition {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long productId;
    private String identifier;
    private String name;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String description;
    @TableField(typeHandler = ServiceParamsTypeHandler.class)
    private List<ServiceParam> inputParams;
    private Integer timeoutSeconds;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
