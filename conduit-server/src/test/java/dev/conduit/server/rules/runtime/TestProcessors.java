package dev.conduit.server.rules.runtime;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 测试用处理器：状态是字符串日志，实例键由构造参数决定，可变配置版本。
 */
final class TestProcessors {

    private TestProcessors() {
    }

    /** 记录每次回调到状态字符串，并按事件发出副作用键与定时器。 */
    static final class Recorder implements KeyedProcessor<String> {
        private final String id;
        Set<String> keys;
        long version = 0;
        long timerDelay = -1;

        Recorder(String id, Set<String> keys) {
            this.id = id;
            this.keys = keys;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public Set<String> instanceKeys(DeviceEvent e) {
            return keys;
        }

        @Override
        public String onMessage(DeviceEvent e, String ik, String st, Effects fx) {
            String s = (st == null ? "" : st) + (e.outOfOrder() ? "O" : "M");
            fx.sideEffect(id + "/" + ik + "/" + e.deviceKey() + "/" + e.ts(), () -> { });
            if (timerDelay >= 0 && !e.outOfOrder()) {
                fx.schedule(e.deviceKey(), ik, e.ts() + timerDelay);
            }
            return s;
        }

        @Override
        public String onTimer(DeviceTimer t, String ik, String st, Effects fx) {
            fx.sideEffect(id + "/timer/" + t.deviceKey() + "/" + t.fireAt(), () -> { });
            return st + "T";
        }

        @Override
        public long configVersion(String ik) {
            return version;
        }

        @Override
        public String onConfigChanged(String ik, String st, Effects fx) {
            return st + "C";
        }

        @Override
        public byte[] encode(String s) {
            return s.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String decode(byte[] b) {
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    static ProcessorRegistry registry(KeyedProcessor<?>... ps) {
        return new ProcessorRegistry(new ArrayList<>(List.of(ps)));
    }
}
