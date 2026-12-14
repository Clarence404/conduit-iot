package dev.conduit.common.command;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link RedisDownlinkBus#decodeAll} 单元测试：坏条目被挑出、不影响同批其他条目。 */
class RedisDownlinkBusTest {

    private static MapRecord<String, Object, Object> record(String id, Map<String, String> fields) {
        Map<Object, Object> raw = new LinkedHashMap<>(fields);
        return StreamRecords.newRecord().in("k").withId(RecordId.of(id)).ofMap(raw);
    }

    @Test
    void decodesGoodEntriesAndCollectsMalformedOnes() {
        DownlinkCommand good = new DownlinkCommand("c-1", "pk1", "dk1", "down/service", "{}", 99L);
        List<MapRecord<String, Object, Object>> records = List.of(
                record("1-0", DownlinkCodec.toFields(good)),
                record("2-0", Map.of("cid", "c-bad")),
                record("3-0", Map.of("cid", "c-x", "pk", "p", "dk", "d", "topic", "t", "payload", "{}",
                        "expiresAt", "not-a-number")),
                record("4-0", DownlinkCodec.toFields(good)));
        List<String> malformed = new ArrayList<>();

        List<DownlinkDelivery> got = RedisDownlinkBus.decodeAll(records, id -> 3L, malformed);

        assertThat(got).extracting(DownlinkDelivery::id).containsExactly("1-0", "4-0");
        assertThat(got).allSatisfy(d -> {
            assertThat(d.command()).isEqualTo(good);
            assertThat(d.deliveryCount()).isEqualTo(3L);
        });
        assertThat(malformed).containsExactly("2-0", "3-0");
    }

    @Test
    void entryWithoutFullTopicKeepsTheOldFieldSet() {
        DownlinkCommand c = new DownlinkCommand("c-1", "pk1", "dk1", "down/service", "{}", 99L);

        Map<String, String> fields = DownlinkCodec.toFields(c);

        assertThat(fields).containsOnlyKeys("cid", "pk", "dk", "topic", "payload", "expiresAt");
        assertThat(c.fullTopic()).isNull();
        assertThat(DownlinkCodec.fromFields(fields)).isEqualTo(c);
    }

    @Test
    void fullTopicRoundTripsAndOldEntriesDecodeWithoutIt() {
        DownlinkCommand viaGateway = new DownlinkCommand("c-2", "pk1", "child-1", "down/service",
                "{\"deviceKey\":\"child-1\"}", 99L, DownlinkCommand.Kind.COMMAND, "conduit/gwpk/gw-1/down/sub/service");

        Map<String, String> fields = DownlinkCodec.toFields(viaGateway);

        assertThat(fields).containsEntry("fullTopic", "conduit/gwpk/gw-1/down/sub/service");
        assertThat(DownlinkCodec.fromFields(fields)).isEqualTo(viaGateway);
        // 旧版写出的条目（没有 fullTopic 字段）照旧解码，fullTopic 为空
        Map<String, String> old = new LinkedHashMap<>(fields);
        old.remove("fullTopic");
        assertThat(DownlinkCodec.fromFields(old).fullTopic()).isNull();
    }
}
