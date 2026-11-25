package dev.conduit.server.command;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 设备指令记录的 MyBatis-Plus Mapper，受租户拦截器过滤；调用方须先经受范围过滤的设备查询拿到 device_id。 */
@Mapper
public interface DeviceCommandMapper extends BaseMapper<DeviceCommand> {
}
