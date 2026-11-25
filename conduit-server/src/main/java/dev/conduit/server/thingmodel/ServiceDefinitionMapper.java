package dev.conduit.server.thingmodel;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 产品服务定义的 MyBatis-Plus Mapper，受租户拦截器过滤。 */
@Mapper
public interface ServiceDefinitionMapper extends BaseMapper<ServiceDefinition> {
}
