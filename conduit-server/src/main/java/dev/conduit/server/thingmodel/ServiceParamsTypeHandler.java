package dev.conduit.server.thingmodel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;

/** input_params（jsonb）与 List&lt;ServiceParam&gt; 互转。以 Types.OTHER 绑定字符串，PostgreSQL 才会按 jsonb 接收。 */
public class ServiceParamsTypeHandler extends BaseTypeHandler<List<ServiceParam>> {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<ServiceParam>> TYPE = new TypeReference<>() {
    };

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, List<ServiceParam> parameter, JdbcType jdbcType)
            throws SQLException {
        try {
            ps.setObject(i, MAPPER.writeValueAsString(parameter), Types.OTHER);
        } catch (JsonProcessingException e) {
            throw new SQLException("Cannot serialize service params", e);
        }
    }

    @Override
    public List<ServiceParam> getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parse(rs.getString(columnName));
    }

    @Override
    public List<ServiceParam> getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parse(rs.getString(columnIndex));
    }

    @Override
    public List<ServiceParam> getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parse(cs.getString(columnIndex));
    }

    /**
     * 解析 jsonb 文本；列为 NULL 返回空列表（列本身 not null，仅防御），JSON 非法抛 SQLException。
     */
    private static List<ServiceParam> parse(String json) throws SQLException {
        if (json == null) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, TYPE);
        } catch (JsonProcessingException e) {
            throw new SQLException("Cannot parse service params", e);
        }
    }
}
