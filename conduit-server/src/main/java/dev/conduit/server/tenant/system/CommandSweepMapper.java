package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;

/**
 * 系统模式下跨租户的指令超时清扫与过期记录清理（CommandSweeper 专用）。
 * 都是单条带条件的语句，多个 server 实例并行执行也安全；按 (status, expires_at) 索引查找。
 */
@Mapper
public interface CommandSweepMapper {

    /**
     * 把 from 状态且 {@code expires_at < expiresBefore} 的指令改为 TIMED_OUT（结果未知），写入 failureReason 与 finished_at。
     *
     * @return 改动的行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update device_command
               set status = 'TIMED_OUT',
                   failure_reason = #{failureReason,jdbcType=VARCHAR},
                   finished_at = #{now}
             where status = #{from} and expires_at < #{expiresBefore}
            """)
    int timeOut(@Param("from") String from, @Param("failureReason") String failureReason,
                @Param("expiresBefore") OffsetDateTime expiresBefore, @Param("now") OffsetDateTime now);

    /**
     * 删除创建时间早于 cutoff 的指令记录（保留期清理）。
     *
     * @return 删除的行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("delete from device_command where created_at < #{cutoff}")
    int purgeCreatedBefore(@Param("cutoff") OffsetDateTime cutoff);
}
