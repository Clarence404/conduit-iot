package dev.conduit.server.shadow;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 设备影子的 MyBatis-Plus Mapper，受租户拦截器过滤。device_id 须来自已经过租户与范围过滤的设备查询，
 * 或（流水线）在 {@code TenantContext.callAs} 中以身份缓存给出的可信 tenant_id 访问。
 * 所有改写语句都是带条件的单条 UPDATE，乱序、重复与并发都不会让版本回退。
 */
@Mapper
public interface DeviceShadowMapper extends BaseMapper<DeviceShadow> {

    /**
     * 有待设备确认（{@code acked_version < version}）且当前版本未被拒绝的影子所对应的设备。
     *
     * @param deviceKey 设备 Key
     * @param deviceId  设备 id（即影子行主键）
     */
    record UnackedDevice(String deviceKey, long deviceId) {
    }

    /**
     * 在当前租户内，从给定设备中找出影子尚待确认、且当前版本未被拒绝的设备（上线触发补发用，一批一次查询）。
     * 两张表都受租户拦截器过滤。
     */
    @Select("""
            <script>
            select d.device_key as deviceKey, s.device_id as deviceId
              from device_shadow s
              join device d on d.id = s.device_id and d.tenant_id = s.tenant_id
             where s.acked_version &lt; s.version
               and s.rejected_version is distinct from s.version
               and d.device_key in
               <foreach collection="deviceKeys" item="k" open="(" separator="," close=")">#{k}</foreach>
            </script>
            """)
    List<UnackedDevice> findUnacked(@Param("deviceKeys") Collection<String> deviceKeys);

    /** 没有影子行时插入 version 0 的空影子；已有行（含并发插入）时什么也不做。 */
    @Insert("""
            insert into device_shadow (device_id, tenant_id) values (#{deviceId}, #{tenantId})
            on conflict (device_id) do nothing
            """)
    int insertIfAbsent(@Param("tenantId") long tenantId, @Param("deviceId") long deviceId);

    /** 在事务中锁定并读取影子行，串行化同一设备期望值的修改；行不存在返回 null。 */
    @Select("select * from device_shadow where device_id = #{deviceId} for update")
    @Results(id = "lockedShadow", value = {
            @Result(column = "device_id", property = "deviceId", id = true),
            @Result(column = "tenant_id", property = "tenantId"),
            @Result(column = "desired", property = "desired", typeHandler = DesiredMapTypeHandler.class),
            @Result(column = "version", property = "version"),
            @Result(column = "acked_version", property = "ackedVersion"),
            @Result(column = "acked_at", property = "ackedAt"),
            @Result(column = "rejected_version", property = "rejectedVersion"),
            @Result(column = "reject_code", property = "rejectCode"),
            @Result(column = "reject_message", property = "rejectMessage"),
            @Result(column = "reject_property", property = "rejectProperty"),
            @Result(column = "rejected_at", property = "rejectedAt"),
            @Result(column = "last_sent_version", property = "lastSentVersion"),
            @Result(column = "last_sent_at", property = "lastSentAt"),
            @Result(column = "send_attempts", property = "sendAttempts"),
            @Result(column = "updated_at", property = "updatedAt")
    })
    DeviceShadow lockById(@Param("deviceId") long deviceId);

    /** 写入新的期望值文档与版本。 */
    @Update("""
            update device_shadow
               set desired = #{desired,typeHandler=dev.conduit.server.shadow.DesiredMapTypeHandler},
                   version = #{version}, updated_at = now()
             where device_id = #{deviceId}
            """)
    int saveDesired(@Param("deviceId") long deviceId, @Param("desired") Map<String, DesiredEntry> desired,
                    @Param("version") long version);

    /**
     * 记录 code = 0 的确认：仅当确认版本高于已确认版本时推进 acked_version（旧版本、重复确认不改行）；
     * 新的已确认版本不低于记录的拒绝版本时清空拒绝。确认版本不得超过平台当前版本。
     */
    @Update("""
            update device_shadow
               set acked_version = #{version}, acked_at = #{at},
                   rejected_version = case when rejected_version <= #{version} then null else rejected_version end,
                   reject_code = case when rejected_version <= #{version} then null else reject_code end,
                   reject_message = case when rejected_version <= #{version} then null else reject_message end,
                   reject_property = case when rejected_version <= #{version} then null else reject_property end,
                   rejected_at = case when rejected_version <= #{version} then null else rejected_at end
             where device_id = #{deviceId} and tenant_id = #{tenantId}
               and acked_version < #{version} and version >= #{version}
            """)
    int applyAck(@Param("tenantId") long tenantId, @Param("deviceId") long deviceId, @Param("version") long version,
                 @Param("at") OffsetDateTime at);

    /**
     * 记录 code != 0 的拒绝：仅当被拒版本高于已确认版本、不超过当前版本，且不低于已记录的拒绝版本（或尚无拒绝）时记录；
     * 较旧的拒绝晚到不覆盖较新的；与已记录内容完全相同的重复拒绝不改行。
     */
    @Update("""
            update device_shadow
               set rejected_version = #{version}, reject_code = #{code}, reject_message = #{message,jdbcType=VARCHAR},
                   reject_property = #{property,jdbcType=VARCHAR}, rejected_at = #{at}
             where device_id = #{deviceId} and tenant_id = #{tenantId}
               and #{version} > acked_version and version >= #{version}
               and (rejected_version is null or #{version} >= rejected_version)
               and not (rejected_version is not distinct from #{version} and reject_code is not distinct from #{code}
                        and reject_message is not distinct from #{message,jdbcType=VARCHAR}
                        and reject_property is not distinct from #{property,jdbcType=VARCHAR})
            """)
    int applyReject(@Param("tenantId") long tenantId, @Param("deviceId") long deviceId,
                    @Param("version") long version, @Param("code") int code,
                    @Param("message") String message, @Param("property") String property,
                    @Param("at") OffsetDateTime at);

    /**
     * 原子认领一次下发：文档版本仍为 version 时，与上次下发的版本不同则 send_attempts 归 1；
     * 同一版本仅当 last_sent_at 为空或早于 notSentSince 时 +1。匹配 0 行表示已被别的实例认领或版本已变。
     */
    @Update("""
            update device_shadow
               set send_attempts = case when last_sent_version is not distinct from #{version} then send_attempts + 1
                                        else 1 end,
                   last_sent_version = #{version}, last_sent_at = #{at}
             where device_id = #{deviceId} and version = #{version}
               and (last_sent_version is distinct from #{version}
                    or last_sent_at is null or last_sent_at < #{notSentSince})
            """)
    int markSent(@Param("deviceId") long deviceId, @Param("version") long version, @Param("at") OffsetDateTime at,
                 @Param("notSentSince") OffsetDateTime notSentSince);
}
