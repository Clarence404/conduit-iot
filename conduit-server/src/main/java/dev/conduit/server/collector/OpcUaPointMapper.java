package dev.conduit.server.collector;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** OPC UA 点表的一行（受租户过滤）。 */
@Mapper
public interface OpcUaPointMapper extends BaseMapper<OpcUaPoint> {
}
