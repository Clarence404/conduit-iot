package dev.conduit.server.collector;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 一台设备用哪个 OPC UA 连接（受租户过滤）。 */
@Mapper
public interface OpcUaAddressMapper extends BaseMapper<OpcUaAddress> {
}
