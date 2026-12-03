package dev.conduit.server.batch;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 设备执行记录的 MyBatis-Plus Mapper，受租户拦截器过滤。调用方须先经可见性检查拿到任务 id。
 */
@Mapper
public interface BatchJobItemMapper extends BaseMapper<BatchJobItem> {

    /** 一次批量插入的最大行数：每行 5 个参数，1000 行远低于 PostgreSQL 的 65535 个绑定参数上限。 */
    int INSERT_CHUNK = 1000;

    /**
     * 多行 VALUES 批量插入（状态 PENDING）。调用方按 {@link #INSERT_CHUNK} 分块，并保证在同一事务中。
     */
    @Insert("""
            <script>
            insert into batch_job_item (job_id, tenant_id, device_id, device_key, seq, state)
            values
            <foreach collection="items" item="it" separator=",">
              (#{it.jobId}, #{it.tenantId}, #{it.deviceId}, #{it.deviceKey}, #{it.seq}, 'PENDING')
            </foreach>
            </script>
            """)
    int insertPending(@Param("items") List<BatchJobItem> items);

    /**
     * 把任务中仍为 PENDING 的设备记为 SKIPPED(reason)。返回实际改动的行数，调用方在同一事务中以此调整任务计数。
     * 条件 UPDATE：与执行器的认领（PENDING → RUNNING）互斥，同一台设备只会被其中一方改写。
     */
    @Update("""
            update batch_job_item set state = 'SKIPPED', reason = #{reason}, finished_at = #{now}
             where job_id = #{jobId} and state = 'PENDING'
            """)
    int skipPending(@Param("jobId") long jobId, @Param("reason") String reason, @Param("now") OffsetDateTime now);
}
