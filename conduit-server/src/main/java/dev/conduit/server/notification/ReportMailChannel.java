package dev.conduit.server.notification;

import java.util.List;

/**
 * 报表邮件通道（V0.6-C spec 10）：纯文本正文加可选的一个附件。不复用告警通道 {@code AlarmNotificationChannel}——
 * 它只有纯文本 {@code send(to, subject, body)}。
 * <p>没有任何实现 Bean 时视为「邮件通道未配置」：报表照常生成、停在待发送（READY），文件照常可下载。
 */
public interface ReportMailChannel {

    /**
     * 发送一封报表邮件，每个收件人一封（互不可见），一次提交；部分收件人失败时整次按失败处理、之后整体重试（至少一次）。
     *
     * @param to             收件人地址，非空
     * @param subject        主题（调用方已去掉控制字符）
     * @param body           纯文本正文
     * @param attachmentName 附件文件名；无附件时为 null
     * @param attachment     附件内容（未压缩的 CSV，含 BOM）；无附件时为 null
     * @throws RuntimeException 投递失败（调用方按可重试计次）
     */
    void send(List<String> to, String subject, String body, String attachmentName, byte[] attachment);
}
