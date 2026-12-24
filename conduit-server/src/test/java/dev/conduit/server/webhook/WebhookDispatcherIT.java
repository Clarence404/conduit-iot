package dev.conduit.server.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.alarm.AlarmReconciler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/** 推送的写入与发送（V0.7-B spec 第 4、5 节）：匹配、报文与签名、重试、先后、异常与恢复、到期、停用、并发认领。 */
class WebhookDispatcherIT extends WebhookTestBase {

    @Autowired
    PlatformTransactionManager txManager;
    @Autowired
    AlarmReconciler reconciler;

    /** 时间线每类变化恰好一条；内容、级别、范围、停用、别的租户不匹配时一条也没有；备注与评论不推。 */
    @Test
    void enqueuesOnlyMatching() throws Exception {
        long all = createId("/all", ",\"onHandling\":true");
        long state = createId("/state", "");
        long minor = createId("/minor", ",\"severities\":[\"MINOR\"]");
        String project = unique("p");
        jdbc.update("insert into project (tenant_id, code, name) values (?, ?, '别的项目')", tenant, project);
        long scoped = createId("/scoped", ",\"scope\":{\"projectCode\":\"" + project + "\"}");
        long own = createId("/own", ",\"scope\":{\"siteCode\":\"default\"}");
        long off = createId("/off", "");
        ok(call(admin, HttpMethod.POST, "/" + off + "/disable", null));

        long alarm = opened();
        for (String kind : List.of("RECOVERED", "ACKNOWLEDGED", "CLOSED", "REOPENED", "NOTE", "COMMENT", "ASSIGNED")) {
            timeline(alarm, kind, null, null);
        }

        assertThat(rows(all)).extracting(r -> r.get("event")).containsExactly("alarm.opened", "alarm.recovered",
                "alarm.acknowledged", "alarm.closed", "alarm.reopened");
        assertThat(rows(state)).extracting(r -> r.get("event")).containsExactly("alarm.opened", "alarm.recovered");
        assertThat(rows(own)).hasSize(2);
        assertThat(rows(minor)).isEmpty();
        assertThat(rows(scoped)).isEmpty();
        assertThat(rows(off)).isEmpty();
    }

    @Test
    void rolledBackAlarmLeavesNothing() throws Exception {
        long id = createId("/r", "");
        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            opened();
            s.setRollbackOnly();
        });
        assertThat(rows(id)).isEmpty();
    }

    /** 清理任务的整批恢复（规则已停用）也推送。 */
    @Test
    void reconcilerRecoveryIsPushed() throws Exception {
        long id = createId("/rec", "");
        jdbc.update("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                select ?, ?, '油温过高', 'THRESHOLD', 'MAJOR', product_id, id, 'ACTIVE', now() from device where id = ?
                """, tenant, ruleId, deviceId);
        jdbc.update("update alarm_rule set enabled = false where id = ?", ruleId);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(reconciler, "reconcile");
        assertThat(rows(id)).extracting(r -> r.get("event")).containsExactly("alarm.recovered");
    }

    /** 报文字段、签名可验、按创建人语言；成功后状态正常。 */
    @Test
    void deliversSignedPayload() throws Exception {
        jdbc.update("update app_user set locale = 'en' where username = ?", adminName);
        JsonNode created = create("/hook?token=t", ",\"authorization\":\"Bearer abc\"");
        long id = created.path("webhook").path("id").asLong();
        long alarm = opened();
        dispatcher.runOnce();

        Received r = received.getFirst();
        assertThat(r.path()).isEqualTo("/hook?token=t");
        assertThat(r.headers()).containsEntry("Authorization", "Bearer abc");
        assertThat(r.event()).isEqualTo("alarm.opened");
        JsonNode body = r.json();
        assertThat(body.path("id").asText()).isEqualTo(rows(id).getFirst().get("uid").toString())
                .isEqualTo(r.headers().get("X-conduit-delivery"));
        assertThat(body.path("tenant").asText()).isEqualTo(tenantCode(tenant));
        assertThat(body.path("occurredAt").asText()).matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z");
        assertThat(body.path("device").path("key").asText()).isEqualTo(device.deviceKey());
        assertThat(body.path("device").path("siteCode").asText()).isEqualTo("default");
        assertThat(body.path("alarm").path("id").asLong()).isEqualTo(alarm);
        assertThat(body.path("alarm").path("severity").asText()).isEqualTo("CRITICAL");
        assertThat(body.path("alarm").path("state").asText()).isEqualTo("UNACKED");
        assertThat(body.path("alarm").path("message").asText()).isEqualTo("油温 93 ℃ > 90 ℃ for 3 min");
        long timestamp = Long.parseLong(r.headers().get("X-conduit-timestamp"));
        assertThat(timestamp).isEqualTo(clock.instant().getEpochSecond());
        assertThat(r.headers().get("X-conduit-signature")).isEqualTo(
                WebhookCrypto.signature(created.path("secret").asText(), null, timestamp, r.body()));
        assertThat(view(id).path("health").asText()).isEqualTo("NORMAL");
        assertThat(rows(id).getFirst()).containsEntry("status", "SENT").containsEntry("attempts", 1).containsEntry("http_status", 200);
        dispatcher.runOnce();
        assertThat(received).hasSize(1);
    }

    /** 失败按 10 秒、30 秒…重试，正文与编号不变；同一条告警的后续事件等着，之后按先后到达；别的告警不受影响。 */
    @Test
    void retriesInOrderWithSameBody() throws Exception {
        long id = createId("/o", "");
        long first = opened();
        timeline(first, "RECOVERED", "80", null);
        respond = r -> r.event().equals("alarm.opened") ? 503 : 200;
        dispatcher.runOnce();
        assertThat(at("/o")).extracting(Received::event).containsExactly("alarm.opened");
        assertThat(rows(id).getFirst()).containsEntry("status", "PENDING").containsEntry("error", "HTTP_STATUS")
                .containsEntry("http_status", 503);
        assertThat(view(id).path("health").asText()).isEqualTo("FAILING");

        clock.advance(Duration.ofSeconds(9));
        dispatcher.runOnce();
        assertThat(received).hasSize(1);
        clock.advance(Duration.ofSeconds(1));
        dispatcher.runOnce();
        assertThat(received).hasSize(2);
        clock.advance(Duration.ofSeconds(29));
        dispatcher.runOnce();
        assertThat(received).hasSize(2);

        respond = r -> 200;
        clock.advance(Duration.ofSeconds(1));
        dispatcher.runOnce();
        assertThat(received).extracting(Received::event).containsExactly("alarm.opened", "alarm.opened", "alarm.opened",
                "alarm.recovered");
        assertThat(received.subList(0, 3)).extracting(Received::body).containsOnly(received.getFirst().body());
        assertThat(received.get(0).headers().get("X-conduit-signature"))
                .as("时间戳变了，签名重算").isNotEqualTo(received.get(2).headers().get("X-conduit-signature"));
    }

    /** 连续失败 10 次转为异常：只按间隔试探一条；恢复后积压全部补发。 */
    @Test
    void breaksAndRecovers() throws Exception {
        long id = createId("/b", "");
        for (int i = 0; i < 12; i++) {
            opened();
        }
        respond = r -> 500;
        dispatcher.runOnce();
        assertThat(received).hasSizeBetween(10, 12);
        assertThat(view(id).path("health").asText()).isEqualTo("ABNORMAL");
        int before = received.size();

        clock.advance(Duration.ofSeconds(30));
        dispatcher.runOnce();
        assertThat(received).as("未到试探时刻").hasSize(before);
        clock.advance(Duration.ofMinutes(3));
        dispatcher.runOnce();
        assertThat(received).as("只试一条").hasSize(before + 1);

        respond = r -> 200;
        clock.advance(Duration.ofMinutes(30));
        assertThat(dispatcher.runOnce()).isEqualTo(1);
        assertThat(view(id).path("health").asText()).isEqualTo("NORMAL");
        dispatcher.runOnce();
        assertThat(rows(id)).allMatch(r -> "SENT".equals(r.get("status")));
    }

    /** 对方只拒绝某一条：它自己试满 10 次记失败，不挡别的，也不会让地址一直卡在异常。 */
    @Test
    void poisonDoesNotBlockOthers() throws Exception {
        long id = createId("/p", "");
        long bad = opened();
        respond = r -> r.json().path("alarm").path("id").asLong() == bad ? 400 : 200;
        for (int i = 0; i < 14; i++) {
            opened();
            dispatcher.runOnce();
            clock.advance(Duration.ofHours(1));
        }
        List<java.util.Map<String, Object>> all = rows(id);
        assertThat(all.getFirst()).containsEntry("status", "FAILED").containsEntry("attempts", 10);
        assertThat(all.subList(1, all.size())).allMatch(r -> "SENT".equals(r.get("status")));

        // 只有这一种记录、地址已异常时，新来的一条也能在下一次试探中先被试到
        long only = createId("/q", "");
        long reject = opened();
        respond = r -> r.json().path("alarm").path("id").asLong() == reject ? 400 : 200;
        for (int i = 0; i < 11; i++) {
            dispatcher.runOnce();
            clock.advance(Duration.ofHours(1));
        }
        assertThat(view(only).path("health").asText()).isEqualTo("ABNORMAL");
        long fresh = opened();
        dispatcher.runOnce();
        assertThat(at("/q").getLast().json().path("alarm").path("id").asLong()).isEqualTo(fresh);
        assertThat(view(only).path("health").asText()).isNotEqualTo("ABNORMAL");
    }

    /** 这条产生之后成功过别的、随后对方宕机：按次数早已试满 10 次也不放弃，恢复后补到。 */
    @Test
    void outageLongerThanTenAttemptsStillDelivers() throws Exception {
        long id = createId("/o", "");
        long stuck = opened();
        opened();
        respond = r -> r.json().path("alarm").path("id").asLong() == stuck ? 500 : 200;
        dispatcher.runOnce();
        respond = r -> 503;
        for (int i = 0; i < 20; i++) {
            clock.advance(Duration.ofHours(1));
            dispatcher.runOnce();
        }
        assertThat(rows(id).getFirst()).containsEntry("status", "PENDING");
        respond = r -> 200;
        clock.advance(Duration.ofHours(1));
        dispatcher.runOnce();
        assertThat(rows(id)).allMatch(r -> "SENT".equals(r.get("status")));
    }

    /** 推送正在删除时写告警：等删除提交后跳过，告警照常写入。 */
    @Test
    void deletingPushDoesNotFailAlarms() throws Exception {
        long id = createId("/gone", "");
        opened();
        CompletableFuture<Long> alarm;
        try (java.sql.Connection c = jdbc.getDataSource().getConnection()) {
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                st.executeUpdate("delete from webhook where id = " + id);
                alarm = CompletableFuture.supplyAsync(this::opened);
                Thread.sleep(300);
                assertThat(alarm).isNotDone();
            }
            c.commit();
            c.setAutoCommit(true);
        }
        assertThat(alarm.get(10, java.util.concurrent.TimeUnit.SECONDS)).isPositive();
    }

    /** 72 小时仍没发出的记失败；前一条到期后，同一条告警的后一条可以继续。 */
    @Test
    void expiresAndUnblocks() throws Exception {
        long id = createId("/x", "");
        long alarm = opened();
        respond = r -> 500;
        dispatcher.runOnce();
        clock.advance(Duration.ofHours(73));
        dispatcher.clean();
        assertThat(rows(id).getFirst()).containsEntry("status", "FAILED").containsEntry("error", "EXPIRED");
        timeline(alarm, "RECOVERED", "80", null);
        jdbc.update("update webhook_delivery set expires_at = now() + interval '30 days' where webhook_id = ? and status = 'PENDING'", id);
        respond = r -> 200;
        dispatcher.runOnce();
        assertThat(received.getLast().event()).isEqualTo("alarm.recovered");
    }

    /** 停用放弃未发的；设备删除后还没生成报文的放弃；积压只留最新的。 */
    @Test
    void abandonsWhenDisabledOrSourceGone() throws Exception {
        long id = createId("/d", "");
        opened();
        ok(call(admin, HttpMethod.POST, "/" + id + "/disable", null));
        assertThat(rows(id).getFirst()).containsEntry("status", "ABANDONED").containsEntry("error", "DISABLED");
        ok(call(admin, HttpMethod.POST, "/" + id + "/enable", null));
        dispatcher.runOnce();
        assertThat(received).isEmpty();

        opened();
        jdbc.update("delete from alarm where tenant_id = ?", tenant);
        dispatcher.runOnce();
        assertThat(rows(id).getLast()).containsEntry("status", "ABANDONED").containsEntry("error", "SOURCE_DELETED");

        for (int i = 0; i < 5; i++) {
            opened();
        }
        dispatch.trimBacklog(3, java.time.OffsetDateTime.now(), java.time.OffsetDateTime.now());
        assertThat(rows(id).stream().filter(r -> "BACKLOG".equals(r.get("error")))).hasSize(2);
        assertThat(rows(id).getLast()).containsEntry("status", "PENDING");
    }

    /** 两个发送器同时跑，每条只发一次；租约内进程退出（没写结果）的，到期后以同样的编号与正文重发。 */
    @Test
    void concurrentDispatchersAndCrash() throws Exception {
        long id = createId("/c", "");
        for (int i = 0; i < 30; i++) {
            opened();
        }
        WebhookDispatcher other = newDispatcher();
        CompletableFuture<Void> a = CompletableFuture.runAsync(() -> dispatcher.runOnce());
        CompletableFuture<Void> b = CompletableFuture.runAsync(other::runOnce);
        CompletableFuture.allOf(a, b).join();
        dispatcher.runOnce();
        assertThat(at("/c")).hasSize(30);
        assertThat(at("/c").stream().map(r -> r.headers().get("X-conduit-delivery")).distinct()).hasSize(30);

        opened();
        var now = java.time.OffsetDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
        assertThat(dispatch.claim(id, now, now.plusSeconds(60), 4)).hasSize(1);
        dispatcher.runOnce();
        assertThat(at("/c")).hasSize(30);
        clock.advance(Duration.ofSeconds(60));
        dispatcher.runOnce();
        assertThat(at("/c")).hasSize(31);
    }

    /** 主密钥更换后解不开：不用错误签名发送，转为异常；重新生成后恢复。 */
    @Test
    void unreadableSecretPausesInsteadOfSending() throws Exception {
        long id = createId("/k", "");
        jdbc.update("update webhook set secret_enc = 'AAAA' where id = ?", id);
        opened();
        dispatcher.runOnce();
        assertThat(received).isEmpty();
        assertThat(view(id).path("health").asText()).isEqualTo("ABNORMAL");
        assertThat(view(id).path("lastError").asText()).isEqualTo("SECRET_UNREADABLE");
        expect(call(admin, HttpMethod.POST, "/" + id + "/test", null), 409, "WEBHOOK_SECRET_UNREADABLE");

        String secret = ok(call(admin, HttpMethod.POST, "/" + id + "/rotate-secret", null)).path("secret").asText();
        clock.advance(Duration.ofMinutes(31));
        dispatcher.runOnce();
        Received r = received.getFirst();
        assertThat(r.headers().get("X-conduit-signature")).isEqualTo(WebhookCrypto.signature(secret, null,
                Long.parseLong(r.headers().get("X-conduit-timestamp")), r.body()));
    }

    /** 真实线程：一个地址一直拖到超时，别的推送照常很快收到。 */
    @Test
    void slowTargetDoesNotDelayOthers() throws Exception {
        createId("/slow", "");
        createId("/fast", "");
        respond = r -> {
            if (r.path().equals("/slow")) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return 200;
        };
        clock.now = java.time.Instant.now().plusSeconds(5);
        for (int i = 0; i < 12; i++) {
            opened();
        }
        WebhookDispatcher live = new WebhookDispatcher(dispatch, client, crypto, payloads, new WebhookProperties(List.of(),
                Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofDays(30), true), clock,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        long started = System.nanoTime();
        live.start();
        try {
            while (at("/fast").size() < 12 && System.nanoTime() - started < 10_000_000_000L) {
                Thread.sleep(50);
            }
            assertThat(at("/fast")).hasSize(12);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
        } finally {
            live.stop();
        }
    }
}
