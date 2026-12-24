package dev.conduit.server.user;

import dev.conduit.server.auth.AppUser;
import jakarta.validation.constraints.NotBlank;

import java.time.OffsetDateTime;

/** 用户管理接口的请求与响应对象集合（租户用户管理与平台查看租户用户共用 UserItem）。 */
public final class UserDtos {

    private UserDtos() {
    }

    /**
     * 用户列表项。
     *
     * @param displayName        显示名称；未设置为 null
     * @param role               TENANT_ADMIN 或 TENANT_VIEWER
     * @param status             ACTIVE 或 DISABLED
     * @param mustChangePassword 下次登录是否需要先修改密码
     * @param email              告警邮件收件地址；未填为 null
     * @param alarmEmailEnabled  是否接收告警邮件（本人在个人资料里改）
     */
    public record UserItem(String username, String displayName, String role, String status,
                           boolean mustChangePassword, OffsetDateTime createdAt, String email,
                           boolean alarmEmailEnabled) {

        /** 由实体组装列表项（不含任何密码信息）。 */
        public static UserItem of(AppUser u) {
            return new UserItem(u.getUsername(), u.getDisplayName(), u.getRole(), u.getStatus(),
                    Boolean.TRUE.equals(u.getMustChangePassword()), u.getCreatedAt(), u.getEmail(),
                    !Boolean.FALSE.equals(u.getAlarmEmailEnabled()));
        }
    }

    /** 新建用户；role 只能是 TENANT_ADMIN / TENANT_VIEWER，password 为初始密码（用户首次登录须修改）。 */
    public record CreateUserRequest(@NotBlank(message = "{validation.notBlank}") String username, String displayName, @NotBlank(message = "{validation.notBlank}") String role,
                                    @NotBlank(message = "{validation.notBlank}") String password) {
    }

    /**
     * 修改用户的显示名称（空白即清除）、角色与告警邮箱。{@code email} 只在请求体里出现时才修改（null 或空白清除），
     * 旧界面不带该字段时保持原值。用可变类而不是 record：需要区分「字段缺省」与「显式 null」。
     */
    public static final class UpdateUserRequest {
        private String displayName;
        @NotBlank(message = "{validation.notBlank}")
        private String role;
        private String email;
        private boolean emailPresent;

        public UpdateUserRequest() {
        }

        public UpdateUserRequest(String displayName, String role) {
            this.displayName = displayName;
            this.role = role;
        }

        public String displayName() {
            return displayName;
        }

        public void setDisplayName(String displayName) {
            this.displayName = displayName;
        }

        public String role() {
            return role;
        }

        public void setRole(String role) {
            this.role = role;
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
    }

    /** 重置密码：新的初始密码（用户下次登录须修改）。 */
    public record PasswordRequest(@NotBlank(message = "{validation.notBlank}") String password) {
    }
}
