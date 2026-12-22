package dev.conduit.server.report;

/** 报表运行的原因码（V0.6-C spec 9.3），说明失败、跳过或未投递给任何人的缘由。 */
public enum RunReason {
    /** 发送时没有可投递的收件人。 */
    NO_RECIPIENTS,
    /** 超过行数或内容字节上限，未生成文件。 */
    TOO_LARGE,
    /** 负责人已停用或不存在。 */
    OWNER_DISABLED,
    /** 负责人已没有所需权限。 */
    OWNER_NO_ACCESS,
    /** 租户已停用。 */
    TENANT_DISABLED,
    /** 范围对象解析不到。 */
    SCOPE_NOT_FOUND,
    /** 生成重试耗尽。 */
    GENERATION_ERROR,
    /** 查询被拒绝，重试无意义。 */
    QUERY_ERROR,
    /** 发送重试耗尽。 */
    SEND_ERROR,
    /** 超过可发送时限，不再补发。 */
    MAIL_EXPIRED
}
