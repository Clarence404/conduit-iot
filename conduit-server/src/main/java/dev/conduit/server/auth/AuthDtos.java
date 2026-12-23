package dev.conduit.server.auth;

import jakarta.validation.constraints.NotBlank;

/** 认证与个人接口（{@link AuthController}、{@link MeController}）的请求/响应 DTO 集合。 */
public final class AuthDtos {

    private AuthDtos() {
    }

    /** 登录请求，用户名与密码均不可为空。 */
    public record LoginRequest(@NotBlank(message = "{validation.notBlank}") String username,
                               @NotBlank(message = "{validation.notBlank}") String password) {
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
     * @param locale             账号保存的界面语言 zh-CN / en；未保存为 null（代入时为平台管理员本人的值）
     */
    public record UserView(String username, String displayName, String role, String tenantCode, String tenantName,
                           boolean mustChangePassword, String impersonatedBy, java.util.Set<String> permissions,
                           java.util.Set<String> tenantPermissions, boolean authorizationEnforced, String email,
                           boolean alarmEmailEnabled, String locale) {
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
     * 修改自己的资料。各字段都只在请求体里出现时才修改，缺省保持原值（只改一个字段的请求不会清掉其他字段）；
     * {@code displayName} 与 {@code email} 为 null 或空白表示清除，{@code alarmEmailEnabled} 为 null 表示不改；
     * {@code locale} 只能是 zh-CN / en，null 表示清除。
     * 用可变类而不是 record：需要区分「字段缺省」与「显式 null」。
     */
    public static final class UpdateMeRequest {
        private String displayName;
        private boolean displayNamePresent;
        private String email;
        private boolean emailPresent;
        private Boolean alarmEmailEnabled;
        private String locale;
        private boolean localePresent;

        public UpdateMeRequest() {
        }

        public UpdateMeRequest(String displayName) {
            setDisplayName(displayName);
        }

        /** 请求里的显示名称；只有 {@link #displayNamePresent()} 为 true 时才有意义。 */
        public String displayName() {
            return displayName;
        }

        /** 请求体是否带了 displayName 字段（含显式 null）。 */
        public boolean displayNamePresent() {
            return displayNamePresent;
        }

        public void setDisplayName(String displayName) {
            this.displayName = displayName;
            this.displayNamePresent = true;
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

        /** 请求里的界面语言；只有 {@link #localePresent()} 为 true 时才有意义。 */
        public String locale() {
            return locale;
        }

        /** 请求体是否带了 locale 字段（含显式 null）。 */
        public boolean localePresent() {
            return localePresent;
        }

        public void setLocale(String locale) {
            this.locale = locale;
            this.localePresent = true;
        }
    }

    /** 修改自己的密码。 */
    public record ChangePasswordRequest(@NotBlank(message = "{validation.notBlank}") String oldPassword,
                                        @NotBlank(message = "{validation.notBlank}") String newPassword) {
    }
}
