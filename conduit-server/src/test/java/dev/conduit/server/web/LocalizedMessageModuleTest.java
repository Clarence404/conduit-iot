package dev.conduit.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.device.imports.DeviceImportDtos.RowError;
import dev.conduit.server.web.ItemErrorsException.ItemError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 行 / 逐项说明在序列化时按当前语言本地化，JSON 形状不变。 */
class LocalizedMessageModuleTest {

    private final ObjectMapper json = new ObjectMapper()
            .registerModule(new LocalizedMessageModule(TestErrorMessages.create()));

    @AfterEach
    void reset() {
        LocaleContextHolder.resetLocaleContext();
    }

    private JsonNode write(Object value) throws Exception {
        return json.readTree(json.writeValueAsString(value));
    }

    @Test
    void rowErrorFollowsLocale() throws Exception {
        RowError row = new RowError(3, "name", LocalizedMessage.of("error.FORBIDDEN"));

        LocaleContextHolder.setLocale(ConduitLocaleResolver.EN);
        JsonNode en = write(row);
        LocaleContextHolder.setLocale(ConduitLocaleResolver.ZH_CN);
        JsonNode zh = write(row);

        assertThat(en.path("message").asText()).isEqualTo("Permission denied");
        assertThat(zh.path("message").asText()).isEqualTo("无权限");
        List<String> fields = new ArrayList<>();
        en.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactly("row", "column", "message");
        assertThat(en.path("row").asInt()).isEqualTo(3);
        assertThat(en.path("column").asText()).isEqualTo("name");
    }

    @Test
    void itemErrorShapeAndArgs() throws Exception {
        LocaleContextHolder.setLocale(ConduitLocaleResolver.EN);
        JsonNode node = write(new ItemError("Ua", LocalizedMessage.of("error.INVALID_REQUEST.paramMissing", "page")));
        List<String> fields = new ArrayList<>();
        node.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactly("identifier", "message");
        assertThat(node.path("identifier").asText()).isEqualTo("Ua");
        assertThat(node.path("message").asText()).isEqualTo("Missing parameter page");

        JsonNode noIdentifier = write(new ItemError(null, LocalizedMessage.of("message.paramValue.required", "open")));
        assertThat(noIdentifier.path("identifier").isNull()).isTrue();
        assertThat(noIdentifier.path("message").asText()).isEqualTo("Parameter open: required");
    }

    @Test
    void missingKeyWritesKey() throws Exception {
        LocaleContextHolder.setLocale(ConduitLocaleResolver.EN);
        assertThat(write(new ItemError("x", LocalizedMessage.of("message.noSuchKey"))).path("message").asText())
                .isEqualTo("message.noSuchKey");
    }
}
