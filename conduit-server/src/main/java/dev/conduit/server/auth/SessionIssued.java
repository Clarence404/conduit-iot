package dev.conduit.server.auth;

/** 签发了会话令牌：登录、续期、进入或退出租户。监听方不得阻塞，也不得影响签发。 */
public record SessionIssued(AuthPrincipal principal) {
}
