package dev.conduit.server.apikey;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 平台密钥的 MyBatis-Plus Mapper。「有效」= 未吊销且未过期（数据库时间）：过期的不占数量与名称。 */
@Mapper
public interface PlatformApiKeyMapper extends BaseMapper<PlatformApiKey> {

    /** 取事务级咨询锁，串行化全平台的平台密钥创建（先锁再计数），事务结束自动释放。 */
    @Select("select count(*) from (select pg_advisory_xact_lock(hashtext('conduit:platform-api-key'))) t")
    long lockCreation();

    /** 全平台有效密钥数。 */
    @Select("select count(*) from platform_api_key where status = 'ACTIVE' and expires_at > now()")
    long countUsable();

    /** 有效密钥中是否已有同名的。 */
    @Select("select count(*) > 0 from platform_api_key where name = #{name} and status = 'ACTIVE' and expires_at > now()")
    boolean existsUsableName(@Param("name") String name);
}
