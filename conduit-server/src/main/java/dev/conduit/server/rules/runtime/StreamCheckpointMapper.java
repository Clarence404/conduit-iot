package dev.conduit.server.rules.runtime;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 流存档点表 {@code rule_stream_checkpoint} 的 Mapper（平台级表），分配器用它读「已交接」标志；
 * 存档的写入与交接在 {@link CheckpointStore}（带租约栅栏的事务）。
 */
@Mapper
public interface StreamCheckpointMapper {

    /** 指定 epoch 中已完成向新 epoch 交接的流序号；没有存档行的流不在其中（视为尚未交接）。 */
    @Select("select stream_index from rule_stream_checkpoint where epoch = #{epoch} and handed_over")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    List<Integer> handedOverIndexes(@Param("epoch") long epoch);
}
