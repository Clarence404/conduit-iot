package dev.conduit.transport.coap;

import org.eclipse.californium.core.coap.Request;
import org.eclipse.californium.core.network.Exchange;
import org.eclipse.californium.core.network.KeyMID;
import org.eclipse.californium.core.network.deduplication.Deduplicator;
import org.eclipse.californium.core.network.deduplication.DeduplicatorFactory;
import org.eclipse.californium.core.network.deduplication.SweepDeduplicator;
import org.eclipse.californium.elements.config.Configuration;

import java.util.Arrays;

/**
 * 认重传时连内容一起比（V1.1-D）。库只看来源地址与 16 位消息编号：设备经 NAT 或网页入口转发上来时，不同设备会先后用到
 * 同一个来源端口，编号再碰巧相同，后一台就会被当成重传，得到前一台的「成功」而数据没有保存。
 */
final class SameRequestDeduplicator extends SweepDeduplicator {

    private SameRequestDeduplicator(Configuration config) {
        super(config);
    }

    /** 换掉库的缺省实现；对整个进程有效，本进程只有 CoAP 上报用到这个库。 */
    static void install() {
        DeduplicatorFactory.setDeduplicatorFactory(new DeduplicatorFactory() {
            @Override
            public Deduplicator createDeduplicator(Configuration config) {
                return new SameRequestDeduplicator(config);
            }
        });
    }

    @Override
    public Exchange findPrevious(KeyMID key, Exchange exchange) {
        Exchange previous = super.findPrevious(key, exchange);
        if (previous == null || same(previous.getCurrentRequest(), exchange.getCurrentRequest())) {
            return previous;
        }
        replacePrevious(key, previous, exchange);
        return null;
    }

    private static boolean same(Request a, Request b) {
        return a.getCode() == b.getCode() && a.getToken().equals(b.getToken())
                && a.getOptions().asSortedList().equals(b.getOptions().asSortedList())
                && Arrays.equals(a.getPayload(), b.getPayload());
    }
}
