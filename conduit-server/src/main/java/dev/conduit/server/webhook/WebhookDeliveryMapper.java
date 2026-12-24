package dev.conduit.server.webhook;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;

/** 推送记录的 Mapper，受租户拦截器过滤。告警事件的记录由数据库触发器写入（V35），这里只写设备上下线。 */
@Mapper
public interface WebhookDeliveryMapper extends BaseMapper<WebhookDelivery> {

    /**
     * 为匹配的推送各写一条设备上下线记录（启用、勾选上下线、范围覆盖设备当前站点）。
     *
     * @param event {@code device.online} 或 {@code device.offline}
     * @return 写入条数
     */
    @com.baomidou.mybatisplus.annotation.InterceptorIgnore(tenantLine = "true")
    @Insert("""
            insert into webhook_delivery (tenant_id, webhook_id, event, device_id, order_key, occurred_at, expires_at)
            select w.tenant_id, w.id, #{event}, d.id, 'device:' || d.id, #{at}, now() + interval '72 hours'
              from webhook w
              join device d on d.tenant_id = w.tenant_id and d.device_key = #{deviceKey}
              join site s on s.tenant_id = d.tenant_id and s.id = d.site_id
             where w.tenant_id = #{tenantId} and w.enabled and w.on_presence
               and (w.scope_site_id is null or w.scope_site_id = s.id)
               and (w.scope_project_id is null or w.scope_project_id = s.project_id)
               for key share of w
            """)
    int enqueuePresence(@Param("tenantId") long tenantId, @Param("deviceKey") String deviceKey,
                        @Param("event") String event, @Param("at") OffsetDateTime at);

    /** 删除一个推送的一批记录，返回条数；分批避免一次级联删除长时间占住推送行、挡住写告警。 */
    @com.baomidou.mybatisplus.annotation.InterceptorIgnore(tenantLine = "true")
    @org.apache.ibatis.annotations.Delete("""
            delete from webhook_delivery where id in (
                   select id from webhook_delivery where tenant_id = #{tenantId} and webhook_id = #{webhookId} limit #{limit})
            """)
    int deleteBatch(@Param("tenantId") long tenantId, @Param("webhookId") long webhookId, @Param("limit") int limit);
}
