package dev.conduit.server.forward.sender;

import org.apache.kafka.common.message.ApiVersionsResponseData;
import org.apache.kafka.common.message.MetadataResponseData;
import org.apache.kafka.common.message.ProduceResponseData;
import org.apache.kafka.common.protocol.ApiKeys;
import org.apache.kafka.common.protocol.ApiMessage;
import org.apache.kafka.common.protocol.Errors;
import org.apache.kafka.common.record.BaseRecords;
import org.apache.kafka.common.record.Record;
import org.apache.kafka.common.record.Records;
import org.apache.kafka.common.requests.AbstractRequest;
import org.apache.kafka.common.requests.ProduceRequest;
import org.apache.kafka.common.requests.RequestHeader;
import org.apache.kafka.common.requests.RequestUtils;
import org.apache.kafka.common.requests.ResponseHeader;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** 只会应答版本、元数据与写入三种请求的假 Kafka，用来让「对方告知的服务器地址」可控。 */
final class FakeKafka implements AutoCloseable {

    /** 收到的一条消息。 */
    record Message(String key, String value, Map<String, String> headers) {
    }

    final ServerSocket server;
    final List<Message> messages = new CopyOnWriteArrayList<>();
    final AtomicInteger connections = new AtomicInteger();
    /** 元数据里告诉客户端去连的地址。 */
    volatile String advertisedHost = "localhost";
    volatile int advertisedPort;
    volatile Errors produceError = Errors.NONE;
    volatile boolean topicExists = true;

    FakeKafka() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getByName("localhost"));
        advertisedPort = server.getLocalPort();
        Thread.ofPlatform().daemon().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    connections.incrementAndGet();
                    Thread.ofPlatform().daemon().start(() -> serve(s));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    int port() {
        return server.getLocalPort();
    }

    private void serve(Socket s) {
        try (s) {
            DataInputStream in = new DataInputStream(s.getInputStream());
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            while (true) {
                byte[] raw = new byte[in.readInt()];
                in.readFully(raw);
                ByteBuffer buffer = ByteBuffer.wrap(raw);
                RequestHeader header = RequestHeader.parse(buffer);
                ApiMessage body = switch (header.apiKey()) {
                    case API_VERSIONS -> versions();
                    case METADATA -> metadata();
                    case PRODUCE -> produce((ProduceRequest) AbstractRequest.parseRequest(ApiKeys.PRODUCE,
                            header.apiVersion(), buffer).request);
                    default -> throw new IOException("unexpected " + header.apiKey());
                };
                ResponseHeader rh = header.toResponseHeader();
                ByteBuffer response = RequestUtils.serialize(rh.data(), rh.headerVersion(), body, header.apiVersion());
                byte[] bytes = new byte[response.remaining()];
                response.get(bytes);
                out.writeInt(bytes.length);
                out.write(bytes);
                out.flush();
            }
        } catch (IOException e) {
            // 客户端断开
        }
    }

    private static ApiVersionsResponseData versions() {
        ApiVersionsResponseData d = new ApiVersionsResponseData();
        for (ApiKeys k : List.of(ApiKeys.API_VERSIONS, ApiKeys.METADATA, ApiKeys.PRODUCE)) {
            d.apiKeys().add(new ApiVersionsResponseData.ApiVersion().setApiKey(k.id).setMinVersion(k.oldestVersion())
                    .setMaxVersion(k == ApiKeys.METADATA ? (short) 8 : k == ApiKeys.PRODUCE ? (short) 8 : (short) 3));
        }
        return d;
    }

    private MetadataResponseData metadata() {
        MetadataResponseData d = new MetadataResponseData().setClusterId("fake").setControllerId(1);
        d.brokers().add(new MetadataResponseData.MetadataResponseBroker().setNodeId(1).setHost(advertisedHost)
                .setPort(advertisedPort));
        MetadataResponseData.MetadataResponseTopic t = new MetadataResponseData.MetadataResponseTopic().setName("iot-data");
        if (topicExists) {
            t.partitions().add(new MetadataResponseData.MetadataResponsePartition().setPartitionIndex(0).setLeaderId(1)
                    .setReplicaNodes(List.of(1)).setIsrNodes(List.of(1)));
        } else {
            t.setErrorCode(Errors.UNKNOWN_TOPIC_OR_PARTITION.code());
        }
        d.topics().add(t);
        return d;
    }

    private ProduceResponseData produce(ProduceRequest request) {
        ProduceResponseData d = new ProduceResponseData();
        request.data().topicData().forEach(t -> {
            ProduceResponseData.TopicProduceResponse r = new ProduceResponseData.TopicProduceResponse().setName(t.name());
            t.partitionData().forEach(p -> {
                BaseRecords records = p.records();
                if (produceError == Errors.NONE) {
                    for (Record x : ((Records) records).records()) {
                        Map<String, String> headers = new java.util.HashMap<>();
                        for (var h : x.headers()) {
                            headers.put(h.key(), new String(h.value(), StandardCharsets.UTF_8));
                        }
                        messages.add(new Message(StandardCharsets.UTF_8.decode(x.key()).toString(),
                                StandardCharsets.UTF_8.decode(x.value()).toString(), headers));
                    }
                }
                r.partitionResponses().add(new ProduceResponseData.PartitionProduceResponse().setIndex(p.index())
                        .setErrorCode(produceError.code()));
            });
            d.responses().add(r);
        });
        return d;
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
