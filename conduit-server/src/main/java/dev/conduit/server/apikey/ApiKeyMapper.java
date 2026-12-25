package dev.conduit.server.apikey;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * API 密钥的 MyBatis-Plus Mapper，受租户拦截器过滤（只见当前租户的密钥）。
 * 计数含已过期但未吊销的密钥，供创建时检查上限与重名。
 */
@Mapper
public interface ApiKeyMapper extends BaseMapper<ApiKey> {

    /** 在事务中锁定租户行，串行化同一租户的密钥创建（先锁再计数）；租户不存在返回 null。 */
    @Select("select id from tenant where id = #{tenantId} for no key update")
    Long lockTenant(@Param("tenantId") long tenantId);

    /** 当前租户中该用户未吊销的密钥数。 */
    @Select("select count(*) from api_key where user_id = #{userId} and status = 'ACTIVE'")
    long countActiveByUser(@Param("userId") long userId);

    /** 当前租户未吊销的密钥数。 */
    @Select("select count(*) from api_key where status = 'ACTIVE'")
    long countActive();

    /** 该用户是否已有同名的未吊销密钥。 */
    @Select("select count(*) > 0 from api_key where user_id = #{userId} and name = #{name} and status = 'ACTIVE'")
    boolean existsActiveName(@Param("userId") long userId, @Param("name") String name);
}
