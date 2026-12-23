package dev.conduit.server.apikey;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** API 调用记录的 MyBatis-Plus Mapper，受租户拦截器过滤；只用于查询（写入与清理走 JdbcTemplate）。 */
@Mapper
public interface ApiCallLogMapper extends BaseMapper<ApiCallLog> {
}
