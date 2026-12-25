package dev.conduit.server.forward;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.List;

/** 转发批次的 Mapper，受租户拦截器过滤（租户条件由拦截器加到每个子查询）。 */
@Mapper
public interface ForwardBatchMapper extends BaseMapper<ForwardBatch> {

    /** 条数汇总：积压、最早一批积压的时间、近期送达与失败。 */
    record Totals(long pending, OffsetDateTime oldestPendingAt, long sent, long failed) {
    }

    /** 一小时的送达与失败条数。 */
    record Hour(OffsetDateTime hour, long sent, long failed) {
    }

    /** 一个转发的条数汇总，送达与失败从 {@code since} 算起。 */
    @Select("""
            select (select coalesce(sum(records), 0) from data_forward_batch
                     where forward_id = #{id} and status = 'PENDING') as pending,
                   (select min(created_at) from data_forward_batch
                     where forward_id = #{id} and status = 'PENDING') as oldest_pending_at,
                   (select coalesce(sum(sent), 0) from data_forward_stat
                     where forward_id = #{id} and hour >= #{since}) as sent,
                   (select coalesce(sum(records), 0) from data_forward_batch
                     where forward_id = #{id} and status = 'FAILED'
                       and created_at >= #{since}) as failed
            """)
    Totals totals(@Param("id") long id, @Param("since") OffsetDateTime since);

    /** 每小时的送达（按送达时刻）与失败（按数据到达平台的时刻）条数，没有数据的小时不出现。 */
    @Select("""
            select hour, sum(sent) as sent, sum(failed) as failed from (
                   select hour, sent, 0 as failed from data_forward_stat
                    where forward_id = #{id} and hour >= #{since}
                   union all
                   select date_trunc('hour', created_at, 'UTC'), 0, records from data_forward_batch
                    where forward_id = #{id} and status = 'FAILED' and created_at >= #{since}) x
             group by hour order by hour
            """)
    List<Hour> hours(@Param("id") long id, @Param("since") OffsetDateTime since);

    /** 删除一个转发的一批记录，返回条数；分批避免一次级联删除长时间占住转发行、挡住存档。 */
    @Delete("""
            delete from data_forward_batch where id in (
                   select id from data_forward_batch where forward_id = #{id} limit #{limit})
            """)
    int deleteBatch(@Param("id") long id, @Param("limit") int limit);
}
