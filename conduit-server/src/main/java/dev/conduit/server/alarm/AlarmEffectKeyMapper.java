package dev.conduit.server.alarm;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 规则运行时副作用的键行（表 alarm_effect_key，V0.5-B spec 4.3）。副作用事务的第一条写入：
 * 以 {@code ON CONFLICT DO NOTHING} 插入，影响 0 行即视为已做过，调用方据此跳过其余写入。
 * 不靠撞主键抛异常：告警写入的约定是同一事务内不让任何唯一约束抛 {@code DuplicateKeyException}，
 * 是否已做过一律由影响行数判断。
 */
@Mapper
public interface AlarmEffectKeyMapper {

    /**
     * 插入键行，已存在时什么也不做。
     *
     * @return 影响行数：1 = 首次执行，0 = 之前已做过
     */
    @Insert("insert into alarm_effect_key (effect_key, tenant_id) values (#{key}, #{tenantId}) "
            + "on conflict (effect_key) do nothing")
    int insertIfAbsent(@Param("key") String key, @Param("tenantId") long tenantId);
}
