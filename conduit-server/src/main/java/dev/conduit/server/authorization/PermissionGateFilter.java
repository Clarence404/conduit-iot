package dev.conduit.server.authorization;

import dev.conduit.server.apikey.OpenApiCatalog;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.ProblemWriter;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.*;

/** 路径到稳定权限的唯一映射；未知业务入口失败关闭。资源查询仍在SQL内加范围，直接URL越权404。 */
public class PermissionGateFilter extends OncePerRequestFilter {
    /** 批量调整设备归属入口（V0.6-A）。 */
    static final String ASSIGNMENT_BATCH="/api/v1/devices/assignment/batch";
    /** 多设备最新值入口（V0.6-A）。 */
    static final String LATEST_BATCH="/api/v1/telemetry/latest/batch";
    /** 用 POST 承载查询条件、但不写数据的入口：按读请求处理（只读授权模式照常放行，网关按 .read 权限判断）。 */
    static final Set<String> READ_ONLY_POSTS=Set.of(LATEST_BATCH);
    /**
     * 单条告警的候选被指派人（V0.6-B spec 3.2、3.6）：虽是 GET，按写请求处理——权限码 alarm.ack、只读授权模式拒绝（403）；
     * 缺 alarm.ack 时仍按告警详情路径 404，告警设备范围在服务内按 alarm.ack 判断（范围外 404）。
     */
    static final String ALARM_ASSIGNEES="/api/v1/alarms/\\d+/assignees";
    /**
     * 报表收件人候选（V0.6-C spec 7.1、8）：虽是 GET，按写请求处理——权限码 report.manage、只读授权模式拒绝（403）；
     * 不是数字 id，越权按集合入口 403。范围与类型的数据权限在服务内判断（范围外 404 {@code SCOPE_NOT_FOUND}）。
     */
    static final String REPORT_RECIPIENTS="/api/v1/report-schedules/recipients";
    private final AuthorizationService authorization;
    private final ProblemWriter problems;
    public PermissionGateFilter(AuthorizationService authorization,ProblemWriter problems) { this.authorization=authorization;this.problems=problems; }
    /** 每请求重新解析权限；资源越权404，集合/动作403；请求结束无论成功失败均清理上下文。 */
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        String path=request.getRequestURI();
        if(authentication==null || !(authentication.getPrincipal() instanceof AuthPrincipal actor) || actor.tenantId()==null
                || !path.startsWith("/api/v1/") || path.startsWith("/api/v1/auth/") || path.equals("/api/v1/me") || path.startsWith("/api/v1/me/")
                || path.startsWith("/api/v1/platform/") || path.equals("/api/v1/invitations/accept")
                // OpenAPI 文档（V0.7-A）不对应业务资源，任何已认证身份可下载
                || path.equals(OpenApiCatalog.DOC_PATH)
                // 固件下载只凭升级令牌鉴权（OtaDownloadController），即使请求恰好带着有效 JWT 也不按用户权限判断
                || path.startsWith("/api/v1/ota/download/")) { chain.doFilter(request,response);return; }
        boolean writeGet=writeGet(path);
        boolean read=isRead(request);
        try {
            var scope=authorization.resolve(actor);
            String permission=permission(path,read);
            boolean allowed=scope.any(permission) && (read || scope.writable());
            boolean tenantOnly=path.startsWith("/api/v1/roles") || path.startsWith("/api/v1/users")
                    || (path.equals("/api/v1/projects") && "POST".equals(request.getMethod()))
                    || (!read && (path.startsWith("/api/v1/products") || path.startsWith("/api/v1/customers")))
                    // API 密钥管理（V0.7-A）：读写都要求租户级持有 apikey.manage
                    || path.startsWith("/api/v1/api-keys")
                    // 数据推送（V0.7-B）：读写都要求租户级持有 push.manage
                    || path.startsWith("/api/v1/webhooks") || path.startsWith("/api/v1/data-forwards")
                    // 配置迁移（V0.7-C）：读写都要求租户级持有 config.transfer
                    || path.startsWith("/api/v1/config-");
            if(tenantOnly) allowed=allowed && scope.tenantPermission(permission);
            if(authorization.enforcing()) {
                if(!allowed) {
                    // 直接资源访问统一404；集合/动作入口403。
                    // 批量调整归属是集合动作入口（不是 Key 为 assignment 的设备），缺权限 403
                    boolean resource=(!path.equals(ASSIGNMENT_BATCH) && path.matches("/api/v1/(devices|products|projects|sites|assets|customers)/[^/]+.*"))
                            || path.matches("/api/v1/batch-jobs/\\d+(?:/.*)?")
                            // 告警规则：单条规则与创建入口越权统一 404（创建要求的范围不满足时同样不暴露）
                            || path.matches("/api/v1/alarm-rules/\\d+(?:/.*)?")
                            // 告警详情：设备范围外统一 404（批量确认 /alarms/ack 是集合入口，缺权限 403、范围外的逐条跳过）
                            || path.matches("/api/v1/alarms/\\d+(?:/.*)?")
                            // 仪表盘（V0.6-A）：单个仪表盘（含复制）越权统一 404；列表与创建是集合入口，403
                            || path.matches("/api/v1/dashboards/\\d+(?:/.*)?")
                            // 报表计划（V0.6-C）：单个计划（含启停、立即运行、运行记录）越权统一 404；列表、创建与收件人候选 403
                            || path.matches("/api/v1/report-schedules/\\d+(?:/.*)?")
                            // 报表运行文件下载（V0.6-C）：运行不存在、越权或缺类型的数据权限统一 404
                            || path.matches("/api/v1/report-runs/\\d+(?:/.*)?")
                            // API 密钥（V0.7-A）：单个密钥（吊销、调用记录）越权统一 404；列表是集合入口，403
                            || path.matches("/api/v1/api-keys/\\d+(?:/.*)?")
                            || (path.equals("/api/v1/alarm-rules") && "POST".equals(request.getMethod()));
                    // 按写处理的 GET 在只读模式下被拒是全局模式所致、与资源存在性无关：403（持有权限时）
                    if(writeGet && scope.any(permission) && !scope.writable()) resource=false;
                    throw resource ? ApiException.notFound("NOT_FOUND") : AuthorizationService.forbidden();
                }
                AuthorizationContext.set(scope,permission);
            } else if(!allowed) org.slf4j.LoggerFactory.getLogger(getClass()).info("Authorization shadow denied: user={} method={} path={} permission={}",actor.username(),request.getMethod(),path,permission);
        } catch(ApiException e) {
            if(!authorization.enforcing()) { chain.doFilter(request,response);return; }
            // 每个错误都带稳定错误码：异常自带的码原样透传，否则补状态默认码（403 FORBIDDEN、404 NOT_FOUND）；detail 按请求语言
            problems.write(request,response,e);return;
        }
        try { chain.doFilter(request,response); } finally { AuthorizationContext.clear(); }
    }
    /**
     * 请求是否按读处理（V0.7-A 抽出，与 API 密钥的只读判定共用）：GET / HEAD 为读，但单条告警候选人与报表收件人候选两个 GET
     * 按写处理；{@link #READ_ONLY_POSTS} 里的 POST 为读；其余方法一律为写。路径取 {@code getRequestURI()}。
     */
    public static boolean isRead(HttpServletRequest request) {
        String path=request.getRequestURI();
        String method=request.getMethod();
        return ("GET".equals(method) || "HEAD".equals(method)) && !writeGet(path)
                || ("POST".equals(method) && READ_ONLY_POSTS.contains(path));
    }
    /** 虽是 GET、但按写请求处理的入口。 */
    private static boolean writeGet(String path) {
        return path.matches(ALARM_ASSIGNEES) || path.equals(REPORT_RECIPIENTS);
    }
    /** 业务资源入口到权限码的集中登记；未知入口返回不可授予的哨兵码。 */
    static String permission(String path,boolean read) {
        if(path.startsWith("/api/v1/authorization")) return "tenant.read";
        if(path.startsWith("/api/v1/roles")) return "role.manage";
        if(path.startsWith("/api/v1/invitations")) return "member.manage";
        if(path.matches("/api/v1/projects/[^/]+/members(?:/.*)?")) return "project.member.manage";
        if(path.startsWith("/api/v1/users")) return path.endsWith("/bindings") ? "role.manage" : read ? "member.read" : "member.manage";
        // 批量调整设备归属（V0.6-A）：显式登记在设备子资源规则之前；源设备与目标站点的范围在服务内按 device.manage 查询
        if(path.equals(ASSIGNMENT_BATCH)) return "device.manage";
        // 组织树（V0.6-A）：asset.read 进入，项目 / 站点 / 资产节点另按各自的 read 权限过滤
        if(path.equals("/api/v1/organization/tree")) return "asset.read";
        // 多设备最新值（V0.6-A）：POST 但按读请求处理，设备按 telemetry.latest.read 范围查询，查不到的进 missing
        if(path.equals(LATEST_BATCH)) return "telemetry.latest.read";
        // 范围设备统计（V0.6-A）：不放在 /devices/ 下，避免与 Key 为 stats 的设备冲突
        if(path.equals("/api/v1/device-stats")) return "device.read";
        // CSV 导出（V0.6-B）：集合读入口（缺权限 403、只读模式放行）。设备导出不放在 /devices/ 下，避免与 Key 为 export 的设备冲突；
        // 告警导出 /alarms/export 不是数字 id，不落入告警详情的 404 规则
        if(path.equals("/api/v1/device-exports")) return "device.read";
        if(path.equals("/api/v1/alarms/export")) return "alarm.read";
        // 单设备历史导出：不放在 /devices/ 下（history 子资源规则只认 6 段路径），设备在该权限上下文中按 Key 查询，范围外 404
        if(path.equals("/api/v1/telemetry/history/export")) return "telemetry.history.read";
        if(path.startsWith("/api/v1/devices/")) {
            // 按路径段判定子资源：/api/v1/devices/{key}/{sub}...，key 是第 5 段，子资源名只认第 6 段。
            // 不能用 endsWith：自定义设备 Key 可以恰好等于路由词（如 latest），否则对设备本身的 PUT/DELETE 会被当成读子资源放行。
            String[] seg=path.split("/");
            if(seg.length>=6) {
                switch(seg[5]) {
                    // 设备指令：下发需要 device.command，查询指令记录与设备详情同为 device.read（含 /commands/{id}）
                    case "commands", "shadow" -> { return read ? "device.read" : "device.command"; }
                    // 设备影子：读 device.read（上报值另在服务内按 telemetry.latest.read 判断），修改期望值与重新下发 device.command
                    case "latest" -> { if(seg.length==6) return "telemetry.latest.read"; }
                    case "history" -> { if(seg.length==6) return "telemetry.history.read"; }
                    case "reset-secret" -> { if(seg.length==6) return "device.secret.rotate"; }
                    // 退役（不可逆）按设备管理权限
                    case "retire" -> { if(seg.length==6) return "device.manage"; }
                    // 网关的子设备（V0.4-D）：列表 device.read，绑定与解绑（POST）device.manage；网关与子设备都须在范围内
                    case "sub-devices" -> { return read ? "device.read" : "device.manage"; }
                    // 在线轮换密钥：发起与取消（含 /{id}/cancel）device.secret.rotate，查询轮换记录 device.read
                    case "credential-rotations" -> { return read ? "device.read" : "device.secret.rotate"; }
                    // 单台固件升级：发起与取消（含 /{id}/cancel）device.command，查询升级记录 device.read
                    case "ota-upgrades" -> { return read ? "device.read" : "device.command"; }
                    default -> { }
                }
            }
        }
        // 固件包：查看 product.read，上传与删除 product.manage（产品子资源，写操作按 tenantOnly 规则要求租户级权限）
        if(path.matches("/api/v1/products/[^/]+/firmware(?:/.*)?")) return read ? "product.read" : "product.manage";
        // 设备 CSV 批量导入：device.manage，目标站点范围在服务内逐行判断
        if(path.equals("/api/v1/device-imports")) return "device.manage";
        for(String name:List.of("device","product","customer","project","site","asset"))
            if(path.equals("/api/v1/"+name+"s") || path.startsWith("/api/v1/"+name+"s/")) return name+(read ? ".read" : ".manage");
        // 批量任务：查看 batch.read；预览、创建、暂停、继续、取消 batch.manage（任务范围在服务内显式判断）
        if(path.equals("/api/v1/batch-jobs") || path.startsWith("/api/v1/batch-jobs/")) return read ? "batch.read" : "batch.manage";
        // 告警规则：查看 alarm.read，创建 / 修改 / 启停 / 删除 rule.manage（规则范围在服务内显式判断）
        if(path.equals("/api/v1/alarm-rules") || path.startsWith("/api/v1/alarm-rules/")) return read ? "alarm.read" : "rule.manage";
        // 告警：查看 alarm.read，批量确认 / 指派 / 关闭 / 重新打开、评论 alarm.ack（设备范围在服务内判断）；
        // 单条告警的候选人 GET 按写处理（见 ALARM_ASSIGNEES），得 alarm.ack；租户级候选人 /alarms/assignees 与
        // 我的待处理 /alarms/mine/count 是集合读，得 alarm.read
        if(path.equals("/api/v1/alarms") || path.startsWith("/api/v1/alarms/")) return read ? "alarm.read" : "alarm.ack";
        // 仪表盘（V0.6-A）：查看 dashboard.read，创建 / 修改 / 删除 / 复制 dashboard.manage（仪表盘范围在服务内显式判断）
        if(path.equals("/api/v1/dashboards") || path.startsWith("/api/v1/dashboards/")) return read ? "dashboard.read" : "dashboard.manage";
        // 报表计划（V0.6-C）：查看 report.read；创建 / 修改 / 删除 / 启停 / 立即运行与收件人候选（按写处理的 GET）report.manage。
        // 计划范围与类型的数据权限在服务内显式判断
        if(path.equals("/api/v1/report-schedules") || path.startsWith("/api/v1/report-schedules/")) return read ? "report.read" : "report.manage";
        // 报表运行文件下载（V0.6-C）：report.read；计划范围与类型的数据权限在服务内判断
        if(path.equals("/api/v1/report-runs") || path.startsWith("/api/v1/report-runs/")) return read ? "report.read" : "report.manage";
        // API 密钥管理（V0.7-A）：列表、吊销、调用记录读写同码 apikey.manage（加入 tenantOnly，要求租户级持有）
        if(path.equals("/api/v1/api-keys") || path.startsWith("/api/v1/api-keys/")) return "apikey.manage";
        // 数据推送（V0.7-B）：读写同码（加入 tenantOnly）；推送配置含目标地址，不给只读身份看
        if(path.equals("/api/v1/webhooks") || path.startsWith("/api/v1/webhooks/")) return "push.manage";
        if(path.equals("/api/v1/data-forwards") || path.startsWith("/api/v1/data-forwards/")) return "push.manage";
        // 配置迁移（V0.7-C，加入 tenantOnly）：所选内容各自的权限在服务内另查
        if(path.equals("/api/v1/config-export") || path.equals("/api/v1/config-import") || path.equals("/api/v1/config-import/preview")) return "config.transfer";
        if(path.equals("/api/v1/overview") || path.equals("/api/v1/overview/status") || path.equals("/api/v1/overview/activity")) return "device.read";
        if(path.equals("/api/v1/codecs")) return "product.read";
        return "__unregistered__";
    }
}
