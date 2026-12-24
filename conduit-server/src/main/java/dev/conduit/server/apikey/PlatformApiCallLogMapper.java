package dev.conduit.server.apikey;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 平台密钥调用记录的 MyBatis-Plus Mapper；只用于查询（写入与清理在 {@link ApiAuditWriter}）。 */
@Mapper
public interface PlatformApiCallLogMapper extends BaseMapper<PlatformApiCallLog> {
}
