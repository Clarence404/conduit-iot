package dev.conduit.server.auth;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import dev.conduit.server.auth.AuthDtos.ChangePasswordRequest;
import dev.conduit.server.auth.AuthDtos.UpdateMeRequest;
import dev.conduit.server.auth.AuthDtos.UserView;
import dev.conduit.server.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.OffsetDateTime;

/** 个人设置：修改自己的显示名称、告警邮箱与开关、密码。按令牌中的用户 id 操作（代入时即平台管理员本人）。 */
@Service
public class MeService {

    private static final Logger log = LoggerFactory.getLogger(MeService.class);

    private final AppUserMapper users;
    private final PasswordEncoder encoder;
    private final SessionService sessions;
    private final Clock clock;
    private final UserSessionRegistry registry;

    public MeService(AppUserMapper users, PasswordEncoder encoder, SessionService sessions, Clock clock,
                     UserSessionRegistry registry) {
        this.users = users;
        this.encoder = encoder;
        this.sessions = sessions;
        this.clock = clock;
        this.registry = registry;
    }

    /**
     * 修改自己的资料，只改请求体里出现的字段：displayName（去首尾空白，null 或空白清除）、email（null 或空白清除）、
     * alarmEmailEnabled（「接收告警邮件」开关）、locale（界面语言 zh-CN / en，null 清除）。代入期间改的是平台管理员本人的资料。
     *
     * @return 更新后的当前用户视图
     * @throws ApiException 400：显示名称超过 64 个字符；400 {@code INVALID_EMAIL}：邮箱格式不对或超过 254 个字符；
     *                      400 {@code INVALID_REQUEST}（path = locale）：语言不是 zh-CN / en
     */
    public UserView updateProfile(AuthPrincipal principal, UpdateMeRequest request) {
        String displayName = request.displayNamePresent() ? DisplayNamePolicy.normalize(request.displayName()) : null;
        String email = request.emailPresent() ? EmailPolicy.normalize(request.email()) : null;
        String locale = request.locale();
        if (locale != null && !"zh-CN".equals(locale) && !"en".equals(locale)) {
            throw ApiException.badRequest("INVALID_REQUEST", "locale").with("path", "locale");
        }
        users.update(null, new LambdaUpdateWrapper<AppUser>()
                .eq(AppUser::getId, principal.userId())
                .set(request.displayNamePresent(), AppUser::getDisplayName, displayName)
                .set(request.emailPresent(), AppUser::getEmail, email)
                .set(request.alarmEmailEnabled() != null, AppUser::getAlarmEmailEnabled, request.alarmEmailEnabled())
                .set(request.localePresent(), AppUser::getLocale, locale)
                .set(AppUser::getUpdatedAt, OffsetDateTime.now(clock)));
        return sessions.userView(principal);
    }

    /**
     * 修改自己的密码并清除「需改密码」标记。
     *
     * @return 新的会话身份（调用方据此签发不带 mcp 的令牌）
     * @throws ApiException 409：代入期间；401：用户已不可用；400：原密码错误、新密码不合规或与原密码相同
     */
    @org.springframework.transaction.annotation.Transactional
    public AuthPrincipal changePassword(AuthPrincipal principal, ChangePasswordRequest request) {
        if (principal.impersonating()) {
            throw ApiException.conflict("PASSWORD_CHANGE_WHILE_IMPERSONATING");
        }
        AppUser user = sessions.requireActive(users.selectById(principal.userId()));
        if (!encoder.matches(request.oldPassword(), user.getPasswordHash())) {
            throw ApiException.badRequest("OLD_PASSWORD_INCORRECT");
        }
        PasswordPolicy.requireValid(request.newPassword());
        if (encoder.matches(request.newPassword(), user.getPasswordHash())) {
            throw ApiException.badRequest("PASSWORD_UNCHANGED");
        }
        users.update(null, new LambdaUpdateWrapper<AppUser>()
                .eq(AppUser::getId, user.getId())
                .set(AppUser::getPasswordHash, encoder.encode(request.newPassword()))
                .set(AppUser::getMustChangePassword, false)
                .set(AppUser::getUpdatedAt, OffsetDateTime.now(clock)));
        log.info("User {} changed the password", user.getUsername());
        registry.bumpVersion(user.getId());
        registry.revokeAll(user.getId());
        user.setMustChangePassword(false);
        return sessions.principalOf(user);
    }
}
