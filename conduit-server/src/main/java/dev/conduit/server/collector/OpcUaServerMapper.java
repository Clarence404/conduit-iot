package dev.conduit.server.collector;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 网关要连的一个 OPC UA 服务器（受租户过滤）。 */
@Mapper
public interface OpcUaServerMapper extends BaseMapper<OpcUaServer> {
}
