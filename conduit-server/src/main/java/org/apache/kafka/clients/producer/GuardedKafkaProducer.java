package org.apache.kafka.clients.producer;

import org.apache.kafka.clients.ApiVersions;
import org.apache.kafka.clients.ClientUtils;
import org.apache.kafka.clients.HostResolver;
import org.apache.kafka.clients.KafkaClient;
import org.apache.kafka.clients.producer.internals.ProducerMetadata;
import org.apache.kafka.common.internals.ClusterResourceListeners;
import org.apache.kafka.common.metrics.Metrics;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.utils.LogContext;
import org.apache.kafka.common.utils.Time;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;

/**
 * 每次建立连接都先检查地址的 Kafka 生产者（V0.7-B 数据转发）。Kafka 连上后会告诉客户端其他服务器的地址，客户端随即去连它们；
 * 不检查的话，租户可以用自己的 Kafka 让平台去连内网。标准构造方法不能替换域名解析，因此放在本包中调用包内构造方法，
 * 传入自建的网络客户端：对每台服务器（含对方告知的、含字面 IP）建立连接前都会经过 {@link HostResolver}，并只连它返回的地址。
 * <p>用到的是 Kafka 内部接口：升级 kafka-clients 后须重跑 KafkaForwardSenderTest。
 */
public final class GuardedKafkaProducer extends KafkaProducer<String, byte[]> {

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
                .map(s -> InetSocketAddress.createUnresolved(org.apache.kafka.common.utils.Utils.getHost(s),
                        org.apache.kafka.common.utils.Utils.getPort(s))).toList());
        KafkaClient client = ClientUtils.createNetworkClient(config, config.getString(ProducerConfig.CLIENT_ID_CONFIG),
                new Metrics(), "producer", log, new ApiVersions(), Time.SYSTEM,
                config.getInt(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION),
                config.getInt(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG), metadata, null, resolver, null, null);
        try {
            return new GuardedKafkaProducer(config, metadata, client);
        } catch (RuntimeException e) {
            org.apache.kafka.common.utils.Utils.closeQuietly(client, "kafka client");
            throw e;
        }
    }

    /** 服务器地址是否写对：{@code 主机:端口}，逗号分隔。 */
    public static List<String> hosts(String servers) {
        return java.util.Arrays.stream(servers.split(",")).map(org.apache.kafka.common.utils.Utils::getHost).toList();
    }
}
