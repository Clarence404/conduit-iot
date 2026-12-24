package dev.conduit.server.notification;

import dev.conduit.server.web.Localized;

/** 可替换的邀请链接投递通道；令牌绝不写入日志。 */
public interface InvitationNotificationChannel {
    String key();
    /** 发送邀请；{@code texts} 为邮件语言（邀请人发出邀请时的界面语言）。 */
    void send(String address, String inviteUrl, Localized texts);
}
