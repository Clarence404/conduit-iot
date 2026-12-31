package dev.conduit.server.collector;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;

/** OPC UA 点表的一行（V1.1-C）。含义见 {@link OpcUaDtos.NodeSpec}。 */
@Getter
@Setter
@TableName("opcua_point")
public class OpcUaPoint {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long productId;
    private String property;
    private String node;
    private BigDecimal scale;
    private BigDecimal offsetValue;
}
