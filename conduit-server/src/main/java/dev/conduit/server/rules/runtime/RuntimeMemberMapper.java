package dev.conduit.server.rules.runtime;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 规则运行时成员表 {@code rule_runtime_member} 的 Mapper。表是平台级的（在 TENANT_FREE_TABLES 中），
 * 心跳与存活判断一律取 PostgreSQL {@code now()}，不依赖各实例的应用时钟。
 */
@Mapper
public interface RuntimeMemberMapper {

    /** 写本实例心跳（首次插入并记启动时刻，之后只刷新心跳时刻）。 */
    @Insert("""
            insert into rule_runtime_member (instance_id, heartbeat_at, started_at)
            values (#{instanceId}, now(), now())
            on conflict (instance_id) do update set heartbeat_at = now()
            """)
    int heartbeat(@Param("instanceId") String instanceId);

    /**
     * 存活成员的 instance_id（心跳在 ttl 之内），未排序：调用方在 Java 里按字典序排序，
     * 保证与 Shares 的约定一致而不受数据库排序规则影响。
     */
    @Select("select instance_id from rule_runtime_member "
            + "where heartbeat_at > now() - (#{ttlMillis} * interval '1 millisecond')")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    List<String> alive(@Param("ttlMillis") long ttlMillis);

    /** 删除本实例的成员行（正常停止时调用）。 */
    @Delete("delete from rule_runtime_member where instance_id = #{instanceId}")
    int remove(@Param("instanceId") String instanceId);
}
