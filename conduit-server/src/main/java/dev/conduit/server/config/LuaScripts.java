package dev.conduit.server.config;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.RedisScript;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 从 classpath 加载 Redis Lua 脚本：只在加载时读一次资源，返回以脚本文本构造的 {@link RedisScript}。
 * <p>
 * 不用 {@code RedisScript.of(Resource, …)}：资源型脚本源每次 {@code getSha1()} 都会检查资源是否被修改，
 * 在 fat jar 中即每次打开一个嵌套 jar 的 URL 连接。入库流水线按设备逐条 EVALSHA，
 * 8,000 条/秒时这一项占 server 约 23% 的 CPU 采样（2026-12-02 JFR）。文本型脚本源的 SHA1 只算一次。
 */
public final class LuaScripts {

    private LuaScripts() {
    }

    /**
     * 读取 classpath 上的 Lua 脚本并构造 RedisScript。
     *
     * @param path       classpath 路径，如 {@code redis/latest-update.lua}
     * @param resultType 脚本返回值类型
     * @return 以脚本文本（UTF-8）构造的脚本，SHA1 稳定且不再访问资源
     * @throws IllegalStateException 资源不存在或读取失败（启动期即失败）
     */
    public static <T> RedisScript<T> load(String path, Class<T> resultType) {
        try {
            String text = new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
            return RedisScript.of(text, resultType);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read Lua script " + path, e);
        }
    }
}
