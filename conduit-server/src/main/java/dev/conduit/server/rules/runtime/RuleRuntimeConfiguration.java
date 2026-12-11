package dev.conduit.server.rules.runtime;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 规则运行时的装配：处理器注册表收集上下文中全部 {@link KeyedProcessor} bean（按 {@code @Order} 排序，id 重复则启动失败）。
 * 与运行时的其他 bean 一样只在 {@code conduit.rules.runtime.enabled}（缺省 true）时装配。
 */
@Configuration
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RuleRuntimeConfiguration {

    /** 处理器注册表；没有处理器时为空注册表（运行时照常读流、推进位置与存档）。 */
    @Bean
    public ProcessorRegistry processorRegistry(ObjectProvider<KeyedProcessor<?>> processors) {
        return new ProcessorRegistry(processors.orderedStream().toList());
    }
}
