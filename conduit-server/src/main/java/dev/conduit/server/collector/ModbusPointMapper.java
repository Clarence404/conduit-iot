package dev.conduit.server.collector;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 点表（受租户过滤）。 */
@Mapper
public interface ModbusPointMapper extends BaseMapper<ModbusPoint> {
}
