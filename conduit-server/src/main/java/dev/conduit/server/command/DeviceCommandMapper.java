package dev.conduit.server.command;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;

/**
 * 设备指令记录的 MyBatis-Plus Mapper，受租户拦截器过滤；调用方须先经受范围过滤的设备查询拿到 device_id，
 * 或（流水线）在 {@code TenantContext.callAs} 中以身份缓存给出的可信 tenant_id 访问。
 * 两个状态改写语句都带源状态条件（乐观并发），并显式匹配 tenant_id 与 device_key，防止设备伪造他人指令 id。
 */
@Mapper
public interface DeviceCommandMapper extends BaseMapper<DeviceCommand> {

    /**
     * 按发送报告改写状态。sent_at 只在为空时填入（sentAt 为 null 时保持原值），重复报告不改变已记录的发出时刻。
     * sentAtRecorded 为读到的记录是否已有 sent_at：为 false 时条件里另要求 sent_at 仍为空——规则依赖「没有 sent_at」
     * （TIMED_OUT 才可改写），并发写入者若刚填了 sent_at，本次匹配 0 行，调用方重读后按新状态重算。
     *
     * @return 更新行数；0 表示记录不存在或状态已被他人改动
     */
    @Update("""
            update device_command
               set status = #{to},
                   failure_reason = #{failureReason,jdbcType=VARCHAR},
                   sent_at = coalesce(sent_at, #{sentAt,jdbcType=TIMESTAMP_WITH_TIMEZONE}),
                   finished_at = #{finishedAt,jdbcType=TIMESTAMP_WITH_TIMEZONE}
             where id = #{id} and tenant_id = #{tenantId} and device_key = #{deviceKey} and status = #{from}
               and (sent_at is null or #{sentAtRecorded} = true)
            """)
    int applyDispatch(@Param("id") String id, @Param("tenantId") long tenantId, @Param("deviceKey") String deviceKey,
                      @Param("from") String from, @Param("sentAtRecorded") boolean sentAtRecorded,
                      @Param("to") String to, @Param("failureReason") String failureReason, @Param("sentAt") OffsetDateTime sentAt,
                      @Param("finishedAt") OffsetDateTime finishedAt);

    /**
     * 按设备回执改写状态，写入回执码、消息、原样的 data 与 late_reply，并清空 failure_reason。
     *
     * @return 更新行数；0 表示记录不存在或状态已被他人改动
     */
    @Update("""
            update device_command
               set status = #{to},
                   failure_reason = null,
                   reply_code = #{code},
                   reply_message = #{message,jdbcType=VARCHAR},
                   reply_data = #{data,jdbcType=OTHER,typeHandler=dev.conduit.server.command.JsonNodeTypeHandler},
                   late_reply = #{late},
                   finished_at = #{finishedAt,jdbcType=TIMESTAMP_WITH_TIMEZONE}
             where id = #{id} and tenant_id = #{tenantId} and device_key = #{deviceKey} and status = #{from}
            """)
    int applyReply(@Param("id") String id, @Param("tenantId") long tenantId, @Param("deviceKey") String deviceKey,
                   @Param("from") String from, @Param("to") String to, @Param("code") int code,
                   @Param("message") String message, @Param("data") JsonNode data, @Param("late") boolean late,
                   @Param("finishedAt") OffsetDateTime finishedAt);
}
