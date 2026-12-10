package dev.conduit.server.rules.runtime;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 流租约表 {@code rule_stream_lease} 的 Mapper（平台级表）。租约时间一律取 PostgreSQL {@code now()}：
 * 有效 = {@code lease_until > now()}。每次认领 {@code lease_token + 1}，作为存档写入的栅栏号。
 * 全部是单条带条件的语句，多个实例并发也安全。
 */
@Mapper
public interface StreamLeaseMapper {

    /** 认领的 upsert：行不存在则插入（token 1），已存在且租约为空或已过期才改写并令 token + 1；返回影响行数（0 = 被他人持有）。 */
    @org.apache.ibatis.annotations.Insert("""
            insert into rule_stream_lease (epoch, stream_index, owner, lease_token, lease_until)
            values (#{epoch}, #{index}, #{owner}, 1, now() + (#{leaseSeconds} * interval '1 second'))
            on conflict (epoch, stream_index) do update
               set owner = excluded.owner,
                   lease_token = rule_stream_lease.lease_token + 1,
                   lease_until = excluded.lease_until
             where rule_stream_lease.lease_until is null or rule_stream_lease.lease_until < now()
            """)
    int tryClaim(@Param("epoch") long epoch, @Param("index") int index, @Param("owner") String owner,
                 @Param("leaseSeconds") long leaseSeconds);

    /** 读本实例当前有效持有的租约号，没有时为 null。 */
    @Select("select lease_token from rule_stream_lease where epoch = #{epoch} and stream_index = #{index} "
            + "and owner = #{owner} and lease_until > now()")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    Long heldToken(@Param("epoch") long epoch, @Param("index") int index, @Param("owner") String owner);

    /**
     * 认领一条流：成功返回新的租约号（栅栏号），被他人持有返回 null。
     * 不用 RETURNING（授权拦截器在查询路径上不支持 INSERT），认领后按 owner 回读；
     * 回读不到说明租约在两步之间已被他人接手，同样按抢不到处理。
     */
    default Long claim(long epoch, int index, String owner, long leaseSeconds) {
        if (tryClaim(epoch, index, owner, leaseSeconds) == 0) {
            return null;
        }
        return heldToken(epoch, index, owner);
    }

    /**
     * 续期：仅当仍是 owner、token 未变且租约尚未过期；返回 0 表示已失去租约。
     * 语句超时 5 秒（须短于租约，连接挂死时不让分配线程卡到租约之后；分配器另有本地期限兜底）。
     */
    @Options(timeout = 5)
    @Update("update rule_stream_lease set lease_until = now() + (#{leaseSeconds} * interval '1 second') "
            + "where epoch = #{epoch} and stream_index = #{index} and owner = #{owner} "
            + "and lease_token = #{token} and lease_until > now()")
    int renew(@Param("epoch") long epoch, @Param("index") int index, @Param("owner") String owner,
              @Param("token") long token, @Param("leaseSeconds") long leaseSeconds);

    /** 释放：清空 owner 与到期时刻（保留 token，下次认领继续递增）；返回 0 表示本来就不再持有。 */
    @Update("update rule_stream_lease set owner = null, lease_until = null "
            + "where epoch = #{epoch} and stream_index = #{index} and owner = #{owner} and lease_token = #{token}")
    int release(@Param("epoch") long epoch, @Param("index") int index, @Param("owner") String owner,
                @Param("token") long token);

    /** 锁租约行并返回其有效性查询的原始结果（1 = 仍有效持有）；须在事务内调用，行锁持续到事务结束。 */
    @Select("select 1 from rule_stream_lease where epoch = #{epoch} and stream_index = #{index} "
            + "and owner = #{owner} and lease_token = #{token} and lease_until > now() for update")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    Integer lockHeld(@Param("epoch") long epoch, @Param("index") int index, @Param("owner") String owner,
                     @Param("token") long token);

    /**
     * 存档写入的栅栏：锁租约行并确认本实例仍以该 token 持有且未过期；返回 true 后在同一事务里写存档，
     * 租约不可能在事务期间被他人认领（认领的 upsert 要等行锁）。须在事务内调用。
     */
    default boolean lockAndCheck(long epoch, int index, String owner, long token) {
        return lockHeld(epoch, index, owner, token) != null;
    }
}
