package org.apache.kafka.clients.producer;

import org.apache.kafka.clients.ApiVersions;
import org.apache.kafka.clients.ClientUtils;
import org.apache.kafka.clients.HostResolver;
import org.apache.kafka.clients.KafkaClient;
import org.apache.kafka.clients.MetadataRecoveryStrategy;
import org.apache.kafka.clients.NetworkClient;
import org.apache.kafka.clients.producer.internals.ProducerMetadata;
import org.apache.kafka.common.internals.ClusterResourceListeners;
import org.apache.kafka.common.memory.MemoryPool;
import org.apache.kafka.common.metrics.Metrics;
import org.apache.kafka.common.network.ChannelBuilder;
import org.apache.kafka.common.network.Selector;
import org.apache.kafka.common.security.JaasContext;
import org.apache.kafka.common.security.auth.SecurityProtocol;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.utils.LogContext;
import org.apache.kafka.common.utils.Time;
import org.apache.kafka.common.utils.Utils;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 每次建立连接都先检查地址的 Kafka 生产者（V0.7-B 数据转发）。Kafka 连上后会告诉客户端其他服务器的地址，客户端随即去连它们；
 * 不检查的话，租户可以用自己的 Kafka 让平台去连内网。标准构造方法不能替换域名解析，因此放在本包中调用包内构造方法，
 * 传入自建的网络客户端：对每台服务器（含对方告知的、含字面 IP）建立连接前都会经过 {@link HostResolver}，并只连它返回的地址。
 * <p>用到的是 Kafka 内部接口：升级 kafka-clients 后须重跑 KafkaForwardSenderTest。
 */
public final class GuardedKafkaProducer extends KafkaProducer<String, byte[]> {

    /** 单个应答的上限；正常应答最大的是集群元数据，远小于它。 */
    static final int MAX_RECEIVE = 8 * 1024 * 1024;

    private GuardedKafkaProducer(ProducerConfig config, ProducerMetadata metadata, KafkaClient client) {
        super(config, new StringSerializer(), new ByteArraySerializer(), metadata, client, null, Time.SYSTEM);
    }

    /**
     * 创建生产者。
     *
     * @param settings 须关闭幂等（{@code enable.idempotence=false}）：自建的网络客户端与生产者各有一份版本信息
     * @param resolver 解析并检查一个主机，不允许时抛 UnknownHostException
     */
    public static GuardedKafkaProducer create(Map<String, Object> settings, HostResolver resolver) {
        ProducerConfig config = new ProducerConfig(ProducerConfig.appendSerializerToConfig(settings, new StringSerializer(),
                new ByteArraySerializer()));
        LogContext log = new LogContext("[Forward producer] ");
        ProducerMetadata metadata = new ProducerMetadata(config.getLong(ProducerConfig.RETRY_BACKOFF_MS_CONFIG),
                config.getLong(ProducerConfig.RETRY_BACKOFF_MAX_MS_CONFIG),
                config.getLong(ProducerConfig.METADATA_MAX_AGE_CONFIG),
                config.getLong(ProducerConfig.METADATA_MAX_IDLE_CONFIG), log, new ClusterResourceListeners(), Time.SYSTEM);
        // 不在这里解析：连接时由 resolver 解析并检查
        metadata.bootstrap(config.getList(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG).stream()
                .map(s -> InetSocketAddress.createUnresolved(Utils.getHost(s),
                        Utils.getPort(s))).toList());
        KafkaClient client = client(config, metadata, resolver, log);
        try {
            return new GuardedKafkaProducer(config, metadata, client);
        } catch (RuntimeException e) {
            Utils.closeQuietly(client, "kafka client");
            throw e;
        }
    }

    /**
     * 自建网络客户端：替换域名解析，并限制单个应答的大小。客户端按对方给的 4 字节长度直接分配内存，缺省不设上限：
     * 地址误填成网站时，{@code HTTP} 四个字母会被当成 1.2 GB，整个 server 内存耗尽退出。
     */
    private static KafkaClient client(ProducerConfig config, ProducerMetadata metadata, HostResolver resolver, LogContext log) {
        ChannelBuilder channels = null;
        Selector selector = null;
        try {
            channels = channels(config, log);
            selector = new Selector(MAX_RECEIVE, config.getLong(ProducerConfig.CONNECTIONS_MAX_IDLE_MS_CONFIG),
                    Selector.NO_FAILED_AUTHENTICATION_DELAY, new Metrics(), Time.SYSTEM, "producer", new HashMap<>(), true, false,
                    channels, MemoryPool.NONE, log);
            return new NetworkClient(null, metadata, selector, config.getString(ProducerConfig.CLIENT_ID_CONFIG),
                    config.getInt(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION),
                    config.getLong(ProducerConfig.RECONNECT_BACKOFF_MS_CONFIG),
                    config.getLong(ProducerConfig.RECONNECT_BACKOFF_MAX_MS_CONFIG),
                    config.getInt(ProducerConfig.SEND_BUFFER_CONFIG), config.getInt(ProducerConfig.RECEIVE_BUFFER_CONFIG),
                    config.getInt(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG),
                    config.getLong(ProducerConfig.SOCKET_CONNECTION_SETUP_TIMEOUT_MS_CONFIG),
                    config.getLong(ProducerConfig.SOCKET_CONNECTION_SETUP_TIMEOUT_MAX_MS_CONFIG), Time.SYSTEM, true,
                    new ApiVersions(), null, log, resolver, null, MetadataRecoveryStrategy.NONE);
        } catch (RuntimeException e) {
            Utils.closeQuietly(selector, "selector");
            Utils.closeQuietly(channels, "channel builder");
            throw e;
        }
    }

    /** 需要登录时用带限制的实现，其余用标准实现。 */
    private static ChannelBuilder channels(ProducerConfig config, LogContext log) {
        SecurityProtocol protocol = SecurityProtocol.forName(config.getString("security.protocol"));
        if (protocol != SecurityProtocol.SASL_SSL && protocol != SecurityProtocol.SASL_PLAINTEXT) {
            return ClientUtils.createChannelBuilder(config, Time.SYSTEM, log);
        }
        Map<String, Object> all = new HashMap<>(config.originals());
        all.putAll(config.values());
        ChannelBuilder channels = new LimitedSaslChannelBuilder(protocol, config.getString("sasl.mechanism"),
                JaasContext.loadClientContext(all), log, MAX_RECEIVE);
        channels.configure(all);
        return channels;
    }

    /** 服务器地址是否写对：{@code 主机:端口}，逗号分隔。 */
    public static List<String> hosts(String servers) {
        return java.util.Arrays.stream(servers.split(",")).map(Utils::getHost).toList();
    }
}
