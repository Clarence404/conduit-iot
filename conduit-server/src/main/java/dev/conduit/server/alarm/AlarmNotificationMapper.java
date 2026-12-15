package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** {@link AlarmNotificationEntity} 的 MyBatis-Plus Mapper，受租户拦截器过滤（只见当前租户的行）。 */
@Mapper
public interface AlarmNotificationMapper extends BaseMapper<AlarmNotificationEntity> {
}
