package dev.conduit.server.collector;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 设备的采集地址（受租户过滤）。 */
@Mapper
public interface ModbusAddressMapper extends BaseMapper<ModbusAddress> {
}
