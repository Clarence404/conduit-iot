package dev.conduit.server.shadow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * jsonb 列与 {@code Map<String, DesiredEntry>} 互转（device_shadow.desired）。
 * 以 Types.OTHER 绑定字符串，PostgreSQL 才会按 jsonb 接收；读取时保持属性顺序。
 */
public class DesiredMapTypeHandler extends BaseTypeHandler<Map<String, DesiredEntry>> {

    /**
     * 忽略未知字段：期望值条目以后增加字段（如 V0.4-A3 的 batchJobId）时，尚未升级的读取方不因多出的字段而解析失败。
     */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final TypeReference<LinkedHashMap<String, DesiredEntry>> TYPE = new TypeReference<>() {
    };

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, Map<String, DesiredEntry> parameter,
                                    JdbcType jdbcType) throws SQLException {
        try {
            ps.setObject(i, MAPPER.writeValueAsString(parameter), Types.OTHER);
        } catch (JsonProcessingException e) {
            throw new SQLException("Cannot serialize desired map", e);
        }
    }

    @Override
    public Map<String, DesiredEntry> getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parse(rs.getString(columnName));
    }

    @Override
    public Map<String, DesiredEntry> getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parse(rs.getString(columnIndex));
    }

    @Override
    public Map<String, DesiredEntry> getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parse(cs.getString(columnIndex));
    }

    /** 列为 NULL 返回 null；JSON 非法抛 SQLException。 */
    private static Map<String, DesiredEntry> parse(String json) throws SQLException {
        if (json == null) {
            return null;
        }
        try {
            return MAPPER.readValue(json, TYPE);
        } catch (JsonProcessingException e) {
            throw new SQLException("Cannot parse desired jsonb column", e);
        }
    }
}
