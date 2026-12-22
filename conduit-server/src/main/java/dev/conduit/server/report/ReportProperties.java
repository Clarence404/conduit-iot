package dev.conduit.server.report;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import java.time.Duration;

/**
 * 报表计划配置（前缀 conduit.report，V0.6-C spec 5.7）。非正数、或附件上限大于内容上限时启动失败。
 *
 * @param schedulePoll       扫描到期计划并入队的间隔
 * @param runPoll            认领运行记录（生成、发送）的间隔
 * @param lease              生成认领的租约时长
 * @param retention          运行记录与文件的保留期
 * @param maxContentBytes    单份报表未压缩内容上限，超过记 TOO_LARGE
 * @param maxAttachmentBytes 作邮件附件的上限，超过只在正文提示下载
 * @param sendMaxAge         待发送运行的最长可发送时限（按创建时刻）
 * @param executor           执行器开关（{@code conduit.report.executor.enabled}）；关闭时不启动线程，接口照常。
 *                           测试配置默认关闭
 */
@ConfigurationProperties("conduit.report")
public record ReportProperties(@DefaultValue("30s") Duration schedulePoll,
                               @DefaultValue("5s") Duration runPoll,
                               @DefaultValue("10m") Duration lease,
                               @DefaultValue("90d") Duration retention,
                               @DefaultValue("20MB") DataSize maxContentBytes,
                               @DefaultValue("10MB") DataSize maxAttachmentBytes,
                               @DefaultValue("48h") Duration sendMaxAge,
                               @DefaultValue Executor executor) {

    /**
     * 执行器开关。
     *
     * @param enabled 为 false 时本实例的报表线程不启动
     */
    public record Executor(@DefaultValue("true") boolean enabled) {
    }

    /** 校验时长与大小为正、附件上限不大于内容上限，否则启动失败。 */
    public ReportProperties {
        for (Duration d : new Duration[]{schedulePoll, runPoll, lease, retention, sendMaxAge}) {
            if (d == null || d.isNegative() || d.isZero()) {
                throw new IllegalArgumentException("conduit.report 的时长必须为正数");
            }
        }
        if (maxContentBytes == null || maxContentBytes.toBytes() <= 0
                || maxAttachmentBytes == null || maxAttachmentBytes.toBytes() <= 0) {
            throw new IllegalArgumentException("conduit.report 的 max-content-bytes / max-attachment-bytes 必须为正数");
        }
        if (maxAttachmentBytes.compareTo(maxContentBytes) > 0) {
            throw new IllegalArgumentException("conduit.report.max-attachment-bytes 不得大于 max-content-bytes");
        }
        if (executor == null) {
            executor = new Executor(true);
        }
    }
}
