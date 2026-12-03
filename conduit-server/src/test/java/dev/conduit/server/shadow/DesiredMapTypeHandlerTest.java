package dev.conduit.server.shadow;

import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link DesiredMapTypeHandler}：期望值条目里出现未知字段（以后的新版本写入）时照常解析，已知字段不受影响。 */
class DesiredMapTypeHandlerTest {

    @Test
    void unknownEntryFieldsAreIgnored() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("desired")).thenReturn("""
                {"powerLimit":{"value":80,"updatedAt":5,"updatedBy":"a","version":3,"batchJobId":7,"futureField":{"x":1}}}
                """);

        Map<String, DesiredEntry> parsed = new DesiredMapTypeHandler().getNullableResult(rs, "desired");

        DesiredEntry entry = parsed.get("powerLimit");
        assertThat(entry.value().asInt()).isEqualTo(80);
        assertThat(entry.version()).isEqualTo(3);
        assertThat(entry.batchJobId()).isEqualTo(7L);
    }

    @Test
    void nullColumnStaysNull() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("desired")).thenReturn(null);
        assertThat(new DesiredMapTypeHandler().getNullableResult(rs, "desired")).isNull();
    }
}
