package dev.conduit.server.rules.runtime;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.function.Consumer;

/**
 * 随存档一起提交的旁路（V0.7-B 数据转发）：处理线程把每条已解码的消息交给它，攒下的内容与存档在同一事务里写库。
 * 换主或出错重放时，没存档的那部分连同这里攒的一起丢弃、重新读取，因此既不漏写也不重写。
 */
public interface CheckpointTap {

    /** 不做任何事的旁路。 */
    CheckpointTap NONE = () -> new Session() {
        @Override
        public void accept(DeviceEvent e) {
        }

        @Override
        public boolean full() {
            return false;
        }

        @Override
        public Consumer<JdbcTemplate> prepare() {
            return jdbc -> {
            };
        }

        @Override
        public void clear() {
        }
    };

    /** 为一条流的一次处理会话打开；只由该流的处理线程使用。 */
    Session open();

    /** 一条流攒下、尚未存档的内容。 */
    interface Session {

        /**
         * 收下一条消息。
         *
         * @throws RuntimeException 读库失败等基础设施错误：该流从存档重放
         */
        void accept(DeviceEvent e);

        /** 攒得太多，应立即存档。 */
        boolean full();

        /** 准备写库（压缩等耗时工作在事务外完成），返回在存档事务里执行的写入；不得因目标已删除等业务原因失败。 */
        Consumer<JdbcTemplate> prepare();

        /** 清空：存档成功后，或会话结束时。 */
        void clear();
    }
}
