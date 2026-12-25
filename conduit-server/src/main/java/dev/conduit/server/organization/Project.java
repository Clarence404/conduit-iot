package dev.conduit.server.organization;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

/** 租户内的主要管理与授权边界，可选归属一个客户。 */
@Data
@TableName("project")
public class Project {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    /** 更新时总是写入：清除所属客户需要写 null。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long customerId;
    private String code;
    private String name;
    private String status;
    private Boolean isDefault;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
