package dev.conduit.server.ota;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 固件包与固件块的 MyBatis-Plus Mapper，受租户拦截器过滤（ota_package 与 ota_package_chunk 都带 tenant_id）。
 * 块的读写只经 {@link OtaPackageStore}。
 */
@Mapper
public interface OtaPackageMapper extends BaseMapper<OtaPackage> {

    /**
     * 在事务中锁定固件包行：删除包与发起升级（读包后插入引用它的升级）经同一行锁串行化，
     * 删除时的「无进行中的升级」检查才可靠。
     *
     * @return 包 id；不存在或不属于当前租户时为 null
     */
    @Select("select id from ota_package where id = #{id} for update")
    Long lockById(@Param("id") long id);

    /**
     * 在事务中以共享锁锁定固件包行（发起升级：锁设备行之后、插入引用它的升级之前）。与删除包的 {@link #lockById}
     * 互斥，删除不会插在「包仍存在」的检查与插入升级之间；多个并发发起之间互不阻塞。
     *
     * @return 包 id；不存在或不属于当前租户时为 null
     */
    @Select("select id from ota_package where id = #{id} for share")
    Long lockForShare(@Param("id") long id);

    /** 写入一块固件内容；租户与包须一致（组合外键保证）。 */
    @Insert("""
            insert into ota_package_chunk (tenant_id, package_id, seq, data)
            values (#{tenantId}, #{packageId}, #{seq}, #{data})
            """)
    int insertChunk(@Param("tenantId") long tenantId, @Param("packageId") long packageId, @Param("seq") int seq,
                    @Param("data") byte[] data);

    /**
     * 读一块固件内容。返回列表而不是 {@code byte[]}：MyBatis 会把数组返回值当作多行结果逐元素映射。
     *
     * @return 至多一个元素；块不存在或不属于当前租户时为空
     */
    @Select("select data from ota_package_chunk where package_id = #{packageId} and seq = #{seq}")
    java.util.List<byte[]> selectChunk(@Param("packageId") long packageId, @Param("seq") int seq);

    /**
     * 在事务中锁定本产品的暂存包（保存与删除暂存时使用）。与清扫的删除互斥：保存提交后行已是 READY，清扫按条件不再删除。
     *
     * @return 包 id；不存在、已保存、属于其他产品或其他租户时为 null
     */
    @Select("select id from ota_package where id = #{id} and product_id = #{productId} and state = 'STAGED' for update")
    Long lockStaged(@Param("id") long id, @Param("productId") long productId);

    /**
     * 把已锁定的暂存包保存为正式包：写版本、签名、说明与上传人，上传时刻改为保存时刻。版本重复由唯一约束抛
     * {@code DuplicateKeyException}。
     *
     * @return 更新行数（行已不是 STAGED 时为 0）
     */
    @Update("""
            update ota_package
               set state = 'READY', version = #{version}, sign = #{sign}, sign_alg = #{signAlg},
                   description = #{description}, created_by_name = #{createdByName}, created_at = now()
             where id = #{id} and state = 'STAGED'
            """)
    int promote(@Param("id") long id, @Param("version") String version, @Param("sign") String sign,
                @Param("signAlg") String signAlg, @Param("description") String description,
                @Param("createdByName") String createdByName);

    /** 上传写完全部块后回填大小与 SHA-256（同一事务内，事务外看不到占位值）。 */
    @Update("update ota_package set size_bytes = #{size}, sha256 = #{sha256} where id = #{id}")
    int finishUpload(@Param("id") long id, @Param("size") long size, @Param("sha256") String sha256);
}
