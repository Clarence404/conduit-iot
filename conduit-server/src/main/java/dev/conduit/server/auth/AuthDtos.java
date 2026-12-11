package dev.conduit.server.auth;

import jakarta.validation.constraints.NotBlank;

/** 认证与个人接口（{@link AuthController}、{@link MeController}）的请求/响应 DTO 集合。 */
public final class AuthDtos {

    private AuthDtos() {
    }

    /** 登录请求，用户名与密码均不可为空。 */
    public record LoginRequest(@NotBlank String username, @NotBlank String password) {
    }

    /**
     * 返回给 UI 的当前用户信息（不含任何敏感字段）。
     *
     * @param displayName        显示名称；未设置时为 null（界面显示用户名）
     * @param role               有效角色；代入时为 TENANT_ADMIN
     * @param tenantCode         当前租户编码；未代入的平台管理员为 null
     * @param tenantName         当前租户名称；未代入的平台管理员为 null
     * @param mustChangePassword 是否需要先修改密码（代入时恒为 false）
     * @param impersonatedBy     代入的平台管理员用户名；未代入为 null
     * @param email              告警邮件收件地址；未填为 null（代入时为平台管理员本人的值）
     * @param alarmEmailEnabled  是否接收告警邮件
     */
    public record UserView(String username, String displayName, String role, String tenantCode, String tenantName,
                           boolean mustChangePassword, String impersonatedBy, java.util.Set<String> permissions,
                           java.util.Set<String> tenantPermissions, boolean authorizationEnforced, String email,
                           boolean alarmEmailEnabled) {
    }

    /**
     * 登录、刷新、进入/退出租户、修改密码的响应。
     *
     * @param accessToken access token
     * @param expiresIn   access token 有效期，单位秒
     * @param user        当前用户
     */
    public record TokenResponse(String accessToken, long expiresIn, UserView user) {
    }

    /**
     * 修改自己的资料。{@code displayName} 空白或缺省表示清除（沿用原行为）；{@code email} 与 {@code alarmEmailEnabled}
     * 只在请求体里出现时才修改（旧界面只提交显示名称，不能因此清掉邮箱），{@code email} 为 null 或空白表示清除。
     * 用可变类而不是 record：需要区分「字段缺省」与「显式 null」。
     */
    public static final class UpdateMeRequest {
        private String displayName;
        private String email;
        private boolean emailPresent;
        private Boolean alarmEmailEnabled;

        public UpdateMeRequest() {
        }

        public UpdateMeRequest(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }

        public void setDisplayName(String displayName) {
            this.displayName = displayName;
        }

        /** 请求里的邮箱；只有 {@link #emailPresent()} 为 true 时才有意义。 */
        public String email() {
            return email;
        }

        /** 请求体是否带了 email 字段（含显式 null）。 */
        public boolean emailPresent() {
            return emailPresent;
        }

        public void setEmail(String email) {
            this.email = email;
            this.emailPresent = true;
        }

        /** 告警邮件开关；缺省或 null 表示不改。 */
        public Boolean alarmEmailEnabled() {
            return alarmEmailEnabled;
        }

        public void setAlarmEmailEnabled(Boolean alarmEmailEnabled) {
            this.alarmEmailEnabled = alarmEmailEnabled;
        }
    }

    /** 修改自己的密码。 */
    public record ChangePasswordRequest(@NotBlank String oldPassword, @NotBlank String newPassword) {
    }
}
