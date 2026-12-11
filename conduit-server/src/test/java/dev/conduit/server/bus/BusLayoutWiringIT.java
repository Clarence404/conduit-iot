package dev.conduit.server.bus;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.BusLayoutHolder;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 按生产装配启用布局服务（测试配置默认关闭）：服务随上下文启动、首轮即初始化布局并交给上下文里的持有者，
 * 总线的可读流随之切到分流键。单独的上下文（自己的容器），不影响其他测试类。
 */
@TestPropertySource(properties = {"conduit.bus.layout.enabled=true", "conduit.bus.initial-streams=4",
        "conduit.bus.stream-key=conduit:stream:up"})
class BusLayoutWiringIT extends IntegrationTestBase {

    @Autowired
    BusLayoutService service;

    @Autowired
    BusLayoutHolder holder;

    @Autowired
    MessageBus bus;

    @Test
    void serviceStartsWithContextAndInitializesLayout() {
        await().atMost(10, TimeUnit.SECONDS).until(service::layoutReady);

        BusLayout layout = service.layout().orElseThrow();
        assertThat(layout.streams()).isEqualTo(4);
        assertThat(service.isRunning()).isTrue();
        assertThat(holder.current()).contains(layout);
        assertThat(bus.readableKeys()).containsAll(layout.currentKeys());
    }
}
