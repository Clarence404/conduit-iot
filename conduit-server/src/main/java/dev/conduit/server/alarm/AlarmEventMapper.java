package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/** {@link AlarmEventEntity} 的 MyBatis-Plus Mapper，受租户拦截器过滤（只见当前租户的行）。 */
@Mapper
public interface AlarmEventMapper extends BaseMapper<AlarmEventEntity> {

    /**
     * 一组告警各自的评论数（V0.6-B 告警导出，一次 GROUP BY）。没有评论的告警不在结果中；空集合直接返回空 Map（不查库）。
     *
     * @return 告警 id → 评论（{@code COMMENT} 事件）条数
     */
    default Map<Long, Long> countComments(Collection<Long> alarmIds) {
        Map<Long, Long> counts = new HashMap<>();
        if (alarmIds.isEmpty()) {
            return counts;
        }
        QueryWrapper<AlarmEventEntity> query = new QueryWrapper<AlarmEventEntity>()
                .select("alarm_id as aid", "count(*) as cnt")
                .eq("kind", "COMMENT").in("alarm_id", alarmIds)
                .groupBy("alarm_id");
        for (Map<String, Object> r : selectMaps(query)) {
            counts.put(((Number) r.get("aid")).longValue(), ((Number) r.get("cnt")).longValue());
        }
        return counts;
    }
}
