package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 报表运行记录的 MyBatis-Plus Mapper，受租户拦截器过滤（只见当前租户的运行）。 */
@Mapper
public interface ReportRunMapper extends BaseMapper<ReportRun> {

    /**
     * 读运行的文件内容（gzip 的 CSV），是读取 {@code content} 列的唯一入口。
     *
     * @return 内容字节；运行不存在（含属于其他租户）或没有内容时为 null
     */
    default byte[] selectContent(long runId) {
        List<byte[]> rows = selectContentRows(runId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** {@link #selectContent} 的查询本体：MyBatis 会把 {@code byte[]} 返回类型当作 Byte 数组结果集，须以列表承接。 */
    @Select("select content from report_run where id = #{runId}")
    List<byte[]> selectContentRows(@Param("runId") long runId);
}
