package dev.conduit.server.auth;

import dev.conduit.server.apikey.ApiAuditQueue;
import dev.conduit.server.apikey.ApiKeyAuthFilter;
import dev.conduit.server.apikey.ApiKeyAuthenticator;
import dev.conduit.server.apikey.ApiKeyRateLimiter;
import dev.conduit.server.apikey.OpenApiCatalog;
import dev.conduit.server.apikey.PlatformApiCatalog;
import dev.conduit.server.apikey.PlatformApiKeyAuthenticator;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.authorization.PermissionGateFilter;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.web.ProblemWriter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.time.Clock;

/**
 * Spring Security 配置：无状态 JWT 认证与权限矩阵（spec §3.3，后端统一按路径与方法判断，前端只做隐藏）：
 * <ul>
 *   <li>登录、刷新、登出、/internal/**（EMQX 回调，自行校验）、健康检查（/actuator/health/**）公开；其余 /actuator/** 仅平台管理员；</li>
 *   <li>/api/v1/auth/**、/api/v1/me/**：所有登录用户；</li>
 *   <li>/api/v1/platform/**：平台管理员（代入令牌的有效角色是 TENANT_ADMIN，因此被拒）；</li>
 *   <li>/api/v1/users/**：租户管理员（含代入的平台管理员）；</li>
 *   <li>其余 /api/v1/** 的 GET：租户管理员、只读用户；其他方法：租户管理员。批量任务 /api/v1/batch-jobs/**（V0.4-A3）
 *       沿用这条：shadow 授权模式下租户管理员可预览、创建与控制，只读用户只能查看（含预览在内的 POST 一律 403）。
 *       设备批量导入 /api/v1/device-imports、设备退役 /api/v1/devices/{key}/retire 与在线轮换的发起 / 取消
 *       /api/v1/devices/{key}/credential-rotations/**（V0.4-B）同为 POST，同样只有租户管理员可调用，只读用户只能查看轮换记录；
 *       /api/v1/devices/{key}/ota-upgrades/**（V0.4-C）同理。告警规则 /api/v1/alarm-rules/**、告警 /api/v1/alarms/**（V0.5-B）同理：租户管理员可增删改 / 确认，只读用户只能 GET；
 *       V0.6-B 的指派 / 关闭 / 重新打开 / 评论同理，单条告警候选人 GET /api/v1/alarms/{id}/assignees 也只给租户管理员
 *       （enforce 下交给权限网关），租户级候选人与我的待处理计数只读用户可读。
 *       CSV 导出 GET /api/v1/device-exports、/api/v1/alarms/export（V0.6-B）是普通 GET，沿用这条：租户管理员与只读用户都可导出
 *       （/alarms/export 不匹配单条告警候选人的 {@code /alarms/*}{@code /assignees} 规则）。
 *       报表计划 /api/v1/report-schedules/**（V0.6-C）同理：租户管理员可增删改、启停、立即运行，只读用户可看列表、详情与运行记录；
 *       收件人候选 GET /api/v1/report-schedules/recipients 只给租户管理员（enforce 下交给权限网关）。
 *       本租户 API 密钥管理 /api/v1/api-keys/**（V0.7-A）含 GET 在内只给租户管理员（enforce 下交给权限网关的 apikey.manage）；
 *       为自己创建与吊销密钥走 /api/v1/me/api-keys（所有登录用户，平台管理员与代入身份由接口拒绝）。</li>
 *   <li>GET /api/v1/openapi.json（V0.7-A OpenAPI 文档）：任何已认证身份，含平台管理员；权限网关跳过该路径。</li>
 *   <li>GET /api/v1/ota/download/**（V0.4-C 固件下载）公开：设备没有 JWT，由下载接口凭升级通知里的一次性令牌鉴权，
 *       令牌无效、升级已结束或过期一律 404；权限网关同样放行该路径。</li>
 * </ul>
 * 未认证 401、无权限 403，均为 problem+json（经 {@link ProblemWriter} 按请求语言取目录文字）。过滤器顺序：ApiKeyAuthFilter → JwtAuthFilter → PasswordChangeGateFilter →
 * ImpersonationLogFilter → PermissionGateFilter → 路径矩阵。ApiKeyAuthFilter（V0.7-A）只处理 /api/v1/**（跳过固件下载）且
 * Authorization 为 {@code Bearer cdk_…} 的请求，认证为密钥所属用户后同样经过其后的全部过滤器与路径矩阵；平台密钥 {@code Bearer cdp_…} 同理，身份为创建它的平台管理员；JwtAuthFilter 跳过这类值。
 * 它不注册为 Bean（避免 Servlet 容器重复注册），在这里构造，协作者经本方法参数注入。
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    /** 构建过滤链（规则见类注释）。 */
    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JwtService jwt, ProblemWriter problems,
                                            TenantMapper tenants, AuthorizationService authorization,
                                            UserSessionRegistry registry, ApiKeyAuthenticator apiKeys,
                                            PlatformApiKeyAuthenticator platformKeys,
                                            MeterRegistry meters, Clock clock,
                                            ApiKeyRateLimiter apiKeyLimiter, ApiAuditQueue apiAudit) throws Exception {
        http
                // 无会话 + refresh Cookie 为 SameSite=Strict 且只发往 /api/v1/auth，关闭 CSRF
                .csrf(c -> c.disable())
                .httpBasic(b -> b.disable())
                .formLogin(f -> f.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(rules -> rules
                        .requestMatchers("/api/v1/auth/login", "/api/v1/auth/refresh", "/api/v1/auth/logout",
                                "/api/v1/invitations/accept").permitAll()
                        .requestMatchers("/internal/**").permitAll()
                        // 固件下载：设备没有 JWT，由下载接口自己凭升级通知里的一次性令牌鉴权（无效一律 404）
                        .requestMatchers(HttpMethod.GET, "/api/v1/ota/download/**").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/error").permitAll()
                        .requestMatchers("/actuator/**").hasRole(Roles.PLATFORM_ADMIN)
                        .requestMatchers("/api/v1/auth/**", "/api/v1/me", "/api/v1/me/**").authenticated()
                        .requestMatchers("/api/v1/platform/**").hasRole(Roles.PLATFORM_ADMIN)
                        // 平台接口文档：只给平台管理员与平台密钥
                        .requestMatchers(PlatformApiCatalog.DOC_PATH).hasRole(Roles.PLATFORM_ADMIN)
                        // springdoc 自动开的其他分组地址（含 YAML 变体 openapi.json.yaml/platform）一律拒绝，
                        // 否则会落到下面的通用规则、让租户用户取到平台接口文档
                        .requestMatchers(OpenApiCatalog.DOC_PATH + "/*", OpenApiCatalog.DOC_PATH + ".yaml/*").denyAll()
                        // OpenAPI 文档（V0.7-A）：任何已认证身份（含平台管理员与 API 密钥），须在通用 /api/v1/** 规则之前
                        .requestMatchers(HttpMethod.GET, OpenApiCatalog.DOC_PATH).authenticated()
                        .requestMatchers("/api/v1/users", "/api/v1/users/**").access((authentication, context) ->
                                new org.springframework.security.authorization.AuthorizationDecision(authorization.enforcing()
                                        ? authentication.get().getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN) || a.getAuthority().equals("ROLE_"+Roles.TENANT_VIEWER)) : authentication.get().getAuthorities().stream()
                                        .anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN))))
                        // 多设备最新值（V0.6-A）是 POST 但只读：放在「非 GET 只许管理员」之前，只读成员也可调用
                        .requestMatchers(HttpMethod.POST, "/api/v1/telemetry/latest/batch").hasAnyRole(Roles.TENANT_ADMIN, Roles.TENANT_VIEWER)
                        // 单条告警的候选被指派人（V0.6-B）是 GET 但属于处理告警：与写接口同一规则（shadow 下只给租户管理员）
                        .requestMatchers(HttpMethod.GET, "/api/v1/alarms/*/assignees").access((authentication, context) ->
                                new org.springframework.security.authorization.AuthorizationDecision(authorization.enforcing()
                                        ? authentication.get().getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN) || a.getAuthority().equals("ROLE_"+Roles.TENANT_VIEWER))
                                        : authentication.get().getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN))))
                        // 报表收件人候选（V0.6-C）是 GET 但属于管理报表计划：同写接口规则（shadow 下只给租户管理员）
                        .requestMatchers(HttpMethod.GET, "/api/v1/report-schedules/recipients").access((authentication, context) ->
                                new org.springframework.security.authorization.AuthorizationDecision(authorization.enforcing()
                                        ? authentication.get().getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN) || a.getAuthority().equals("ROLE_"+Roles.TENANT_VIEWER))
                                        : authentication.get().getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN))))
                        // 本租户 API 密钥管理（V0.7-A）与事件推送、数据转发（V0.7-B，push.manage）：含 GET 在内只给租户管理员（shadow），enforce 下交给权限网关（apikey.manage）
                        .requestMatchers("/api/v1/api-keys", "/api/v1/api-keys/**", "/api/v1/webhooks", "/api/v1/webhooks/**",
                                "/api/v1/data-forwards", "/api/v1/data-forwards/**", "/api/v1/config-export",
                                "/api/v1/config-import", "/api/v1/config-import/**").access((authentication, context) ->
                                new org.springframework.security.authorization.AuthorizationDecision(authorization.enforcing()
                                        ? authentication.get().getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN) || a.getAuthority().equals("ROLE_"+Roles.TENANT_VIEWER))
                                        : authentication.get().getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN))))
                        .requestMatchers(HttpMethod.GET, "/api/v1/**").hasAnyRole(Roles.TENANT_ADMIN, Roles.TENANT_VIEWER)
                        .requestMatchers("/api/v1/**").access((authentication, context) ->
                                new org.springframework.security.authorization.AuthorizationDecision(authorization.enforcing()
                                        ? authentication.get().getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN) || a.getAuthority().equals("ROLE_"+Roles.TENANT_VIEWER))
                                        : authentication.get().getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_"+Roles.TENANT_ADMIN))))
                        .anyRequest().authenticated())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) ->
                                problems.write(req, res, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED"))
                        .accessDeniedHandler((req, res, ex) ->
                                problems.write(req, res, HttpStatus.FORBIDDEN, "FORBIDDEN")))
                .addFilterBefore(new JwtAuthFilter(jwt, registry), UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new ApiKeyAuthFilter(apiKeys, platformKeys, problems, meters, clock, apiKeyLimiter, apiAudit), JwtAuthFilter.class)
                .addFilterAfter(new PasswordChangeGateFilter(problems), JwtAuthFilter.class)
                .addFilterAfter(new ImpersonationLogFilter(tenants), PasswordChangeGateFilter.class)
                .addFilterAfter(new PermissionGateFilter(authorization, problems), ImpersonationLogFilter.class);
        return http.build();
    }
}
