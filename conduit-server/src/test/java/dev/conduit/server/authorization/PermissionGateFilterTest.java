package dev.conduit.server.authorization;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

/** 观察模式兼容、未知入口失败关闭及异常退出的线程上下文清理。 */
class PermissionGateFilterTest {
    @AfterEach void clear() { SecurityContextHolder.clearContext(); AuthorizationContext.clear(); }
    private AuthPrincipal actor() {
        var actor=new AuthPrincipal(1L,1L,"test","TENANT_VIEWER",null,false);
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor,null,List.of()));
        return actor;
    }
    @Test void shadowDenialDoesNotChangeLegacyResultOrInstallScope() throws Exception {
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(),true));
        var chain=mock(FilterChain.class);
        var request=new MockHttpServletRequest("GET","/api/v1/devices");
        var response=new MockHttpServletResponse();
        new PermissionGateFilter(service,new ObjectMapper()).doFilter(request,response,chain);
        verify(chain).doFilter(request,response);
        assertThat(AuthorizationContext.current()).isNull();
    }
    @Test void unknownRouteFailsClosedAndExceptionDoesNotLeakRequestScope() throws Exception {
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(new AuthorizedScope.Grant("TENANT_OWNER","TENANT",null,null,PermissionCatalog.ALL)),true));
        var chain=mock(FilterChain.class);
        var response=new MockHttpServletResponse();
        var filter=new PermissionGateFilter(service,new ObjectMapper());
        filter.doFilter(new MockHttpServletRequest("GET","/api/v1/future-resources"),response,chain);
        assertThat(response.getStatus()).isEqualTo(403);
        verifyNoInteractions(chain);
        var request=new MockHttpServletRequest("GET","/api/v1/devices");
        doAnswer(invocation->{assertThat(AuthorizationContext.current()).isNotNull();throw new jakarta.servlet.ServletException("test");}).when(chain).doFilter(eq(request),any());
        assertThatThrownBy(()->filter.doFilter(request,new MockHttpServletResponse(),chain)).isInstanceOf(jakarta.servlet.ServletException.class);
        assertThat(AuthorizationContext.current()).isNull();
    }
    @Test void serviceDefinitionPathsMapToProductPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/products/pk/services",true)).isEqualTo("product.read");
        assertThat(PermissionGateFilter.permission("/api/v1/products/pk/services",false)).isEqualTo("product.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/products/pk/services/reboot",false)).isEqualTo("product.manage");
    }
    @Test void firmwarePackagePathsMapToProductPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/products/pk/firmware",true)).isEqualTo("product.read");
        assertThat(PermissionGateFilter.permission("/api/v1/products/pk/firmware",false)).isEqualTo("product.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/products/pk/firmware/12",false)).isEqualTo("product.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/products/pk/firmware/12",true)).isEqualTo("product.read");
    }
    @Test void deviceImportAndRetirePathsRequireDeviceManage() {
        assertThat(PermissionGateFilter.permission("/api/v1/device-imports",false)).isEqualTo("device.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/retire",false)).isEqualTo("device.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/reset-secret",false)).isEqualTo("device.secret.rotate");
    }
    @Test void deviceKeyEqualToRouteWordIsStillTheDeviceResource() {
        for(String key:List.of("latest","history","shadow","commands","reset-secret","retire","assignment","credential-rotations")) {
            String path="/api/v1/devices/"+key;
            assertThat(PermissionGateFilter.permission(path,true)).as("GET "+key).isEqualTo("device.read");
            assertThat(PermissionGateFilter.permission(path,false)).as("PUT/DELETE "+key).isEqualTo("device.manage");
            // 真实子资源路径照旧
            assertThat(PermissionGateFilter.permission(path+"/latest",true)).isEqualTo("telemetry.latest.read");
            assertThat(PermissionGateFilter.permission(path+"/history",true)).isEqualTo("telemetry.history.read");
            assertThat(PermissionGateFilter.permission(path+"/reset-secret",false)).isEqualTo("device.secret.rotate");
            assertThat(PermissionGateFilter.permission(path+"/retire",false)).isEqualTo("device.manage");
            assertThat(PermissionGateFilter.permission(path+"/commands",false)).isEqualTo("device.command");
            assertThat(PermissionGateFilter.permission(path+"/commands/c-1",true)).isEqualTo("device.read");
            assertThat(PermissionGateFilter.permission(path+"/shadow/desired",false)).isEqualTo("device.command");
            assertThat(PermissionGateFilter.permission(path+"/assignment",false)).isEqualTo("device.manage");
            assertThat(PermissionGateFilter.permission(path+"/credential-rotations",false)).isEqualTo("device.secret.rotate");
            assertThat(PermissionGateFilter.permission(path+"/credential-rotations",true)).isEqualTo("device.read");
        }
    }
    /** 在线轮换：发起与取消（含更深的 /{id}/cancel）需要 device.secret.rotate，查询轮换记录为 device.read。 */
    @Test void credentialRotationPathsMapToRotateAndReadPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/credential-rotations",false)).isEqualTo("device.secret.rotate");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/credential-rotations",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/credential-rotations/r-01J/cancel",false)).isEqualTo("device.secret.rotate");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/credential-rotations/r-01J",true)).isEqualTo("device.read");
        // 设备 Key 恰好叫 credential-rotations：对设备本身的读写仍按设备资源
        assertThat(PermissionGateFilter.permission("/api/v1/devices/credential-rotations",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/credential-rotations",false)).isEqualTo("device.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/credential-rotations/credential-rotations",false)).isEqualTo("device.secret.rotate");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/credential-rotations/latest",true)).isEqualTo("telemetry.latest.read");
    }
    /** 网关子设备（V0.4-D）：列表 device.read，绑定与解绑 device.manage；设备 Key 恰好叫 sub-devices 仍按设备资源。 */
    @Test void subDevicePathsMapToReadAndManagePermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/devices/gw1/sub-devices",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/gw1/sub-devices",false)).isEqualTo("device.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/gw1/sub-devices/unbind",false)).isEqualTo("device.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/sub-devices",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/sub-devices",false)).isEqualTo("device.manage");
    }
    /** 单台升级：发起与取消（含 /{id}/cancel）需要 device.command，查询升级记录为 device.read；设备 Key 恰好叫 ota-upgrades 仍按设备资源。 */
    @Test void otaUpgradePathsMapToCommandAndReadPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/ota-upgrades",false)).isEqualTo("device.command");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/ota-upgrades",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/ota-upgrades/u-01J/cancel",false)).isEqualTo("device.command");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/ota-upgrades/u-01J",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/ota-upgrades",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/ota-upgrades",false)).isEqualTo("device.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/ota-upgrades/ota-upgrades",false)).isEqualTo("device.command");
    }
    /** 固件下载只凭升级令牌鉴权（不经权限网关）：即使请求带着有效 JWT、enforce 下也没有任何权限，过滤器也直接放行。 */
    @Test void otaDownloadPathIsNotGated() throws Exception {
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(),true));
        var chain=mock(FilterChain.class);
        var request=new MockHttpServletRequest("GET","/api/v1/ota/download/u-01J");
        var response=new MockHttpServletResponse();
        new PermissionGateFilter(service,new ObjectMapper()).doFilter(request,response,chain);
        verify(chain).doFilter(request,response);
        assertThat(response.getStatus()).isEqualTo(200);
        verify(service,never()).resolve(any());
        assertThat(AuthorizationContext.current()).isNull();
    }
    @Test void commandPathsMapToCommandAndReadPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/commands",false)).isEqualTo("device.command");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/commands",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/commands/c-x",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/reset-secret",false)).isEqualTo("device.secret.rotate");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1",false)).isEqualTo("device.manage");
    }
    @Test void shadowPathsMapToReadAndCommandPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/shadow",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/shadow/desired",false)).isEqualTo("device.command");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/dk1/shadow/resync",false)).isEqualTo("device.command");
    }
    /** enforce：没有 device.command 的身份下发指令与其他设备写操作一样得 404；有权限的身份放行到服务层再按范围查设备。 */
    @Test void commandIssueWithoutPermissionIs404InEnforceMode() throws Exception {
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        var viewer=new AuthorizedScope.Grant("VIEWER","TENANT",null,null,PermissionCatalog.ROLES.get("VIEWER").permissions());
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(viewer),true));
        var chain=mock(FilterChain.class);
        var filter=new PermissionGateFilter(service,new ObjectMapper());
        var response=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST","/api/v1/devices/dk1/commands"),response,chain);
        assertThat(response.getStatus()).isEqualTo(404);
        verifyNoInteractions(chain);
        // 读指令记录仍按资源规则：有 device.read 即放行
        var read=new MockHttpServletRequest("GET","/api/v1/devices/dk1/commands");
        filter.doFilter(read,new MockHttpServletResponse(),chain);
        verify(chain).doFilter(eq(read),any());
        // 有 device.command（哪怕在别的站点）就放行，由服务层按范围查设备决定 404
        var operator=new AuthorizedScope.Grant("OPERATOR","SITE",2L,3L,PermissionCatalog.ROLES.get("OPERATOR").permissions());
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(operator),true));
        var post=new MockHttpServletRequest("POST","/api/v1/devices/dk1/commands");
        filter.doFilter(post,new MockHttpServletResponse(),chain);
        verify(chain).doFilter(eq(post),any());
    }
    @Test void batchJobPathsMapToBatchPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/batch-jobs",true)).isEqualTo("batch.read");
        assertThat(PermissionGateFilter.permission("/api/v1/batch-jobs",false)).isEqualTo("batch.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/batch-jobs/preview",false)).isEqualTo("batch.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/batch-jobs/12/items",true)).isEqualTo("batch.read");
        assertThat(PermissionGateFilter.permission("/api/v1/batch-jobs/12/cancel",false)).isEqualTo("batch.manage");
    }
    @Test void alarmRulePathsMapToAlarmPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/alarm-rules",true)).isEqualTo("alarm.read");
        assertThat(PermissionGateFilter.permission("/api/v1/alarm-rules/3",true)).isEqualTo("alarm.read");
        assertThat(PermissionGateFilter.permission("/api/v1/alarm-rules",false)).isEqualTo("rule.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/alarm-rules/3/disable",false)).isEqualTo("rule.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/alarm-rules/3",false)).isEqualTo("rule.manage");
    }
    @Test void alarmPathsMapToAlarmPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/alarms",true)).isEqualTo("alarm.read");
        assertThat(PermissionGateFilter.permission("/api/v1/alarms/5",true)).isEqualTo("alarm.read");
        assertThat(PermissionGateFilter.permission("/api/v1/alarms/ack",false)).isEqualTo("alarm.ack");
    }
    /** 内置角色：只读与运维只有 batch.read，项目管理员及以上两者都有。 */
    @Test void builtinRolesBatchGrants() {
        assertThat(PermissionCatalog.ALL).contains("batch.read","batch.manage");
        for(String role:List.of("TENANT_OWNER","TENANT_ADMIN","PROJECT_ADMIN"))
            assertThat(PermissionCatalog.ROLES.get(role).permissions()).as(role).contains("batch.read","batch.manage");
        for(String role:List.of("OPERATOR","VIEWER")) {
            assertThat(PermissionCatalog.ROLES.get(role).permissions()).as(role).contains("batch.read");
            assertThat(PermissionCatalog.ROLES.get(role).permissions()).as(role).doesNotContain("batch.manage");
        }
    }
    /** enforce：没有 batch.manage 时，对具体任务的控制得 404（资源），预览与创建得 403（集合 / 动作）。 */
    @Test void batchWithoutManageIs404ForJobAnd403ForCollection() throws Exception {
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        var operator=new AuthorizedScope.Grant("OPERATOR","PROJECT",2L,null,PermissionCatalog.ROLES.get("OPERATOR").permissions());
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(operator),true));
        var chain=mock(FilterChain.class);
        var filter=new PermissionGateFilter(service,new ObjectMapper());
        var cancel=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST","/api/v1/batch-jobs/5/cancel"),cancel,chain);
        assertThat(cancel.getStatus()).isEqualTo(404);
        var preview=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST","/api/v1/batch-jobs/preview"),preview,chain);
        assertThat(preview.getStatus()).isEqualTo(403);
        var create=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST","/api/v1/batch-jobs"),create,chain);
        assertThat(create.getStatus()).isEqualTo(403);
        verifyNoInteractions(chain);
        var read=new MockHttpServletRequest("GET","/api/v1/batch-jobs/5");
        filter.doFilter(read,new MockHttpServletResponse(),chain);
        verify(chain).doFilter(eq(read),any());
    }
    /** V0.6-A：组织树按 asset.read 进入（节点另按 project / site / asset.read 过滤）。 */
    @Test void treeMapsToAssetRead() {
        assertThat(PermissionGateFilter.permission("/api/v1/organization/tree",true)).isEqualTo("asset.read");
    }
    /** V0.6-A：批量调整归属显式登记为 device.manage，不当作 Key 为 assignment 的设备子资源；无权时 403 而非资源 404。 */
    @Test void assignmentBatchMapsToDeviceManage() throws Exception {
        assertThat(PermissionGateFilter.permission("/api/v1/devices/assignment/batch",false)).isEqualTo("device.manage");
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        var viewer=new AuthorizedScope.Grant("VIEWER","TENANT",null,null,PermissionCatalog.ROLES.get("VIEWER").permissions());
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(viewer),true));
        var chain=mock(FilterChain.class);
        var response=new MockHttpServletResponse();
        new PermissionGateFilter(service,new ObjectMapper())
                .doFilter(new MockHttpServletRequest("POST","/api/v1/devices/assignment/batch"),response,chain);
        assertThat(response.getStatus()).isEqualTo(403);
        verifyNoInteractions(chain);
    }
    /** V0.6-A：多设备最新值是 POST，但按读请求处理：映射 telemetry.latest.read，只读授权模式（不可写）下照常放行。 */
    @Test void latestBatchIsReadForReadOnlyMode() throws Exception {
        assertThat(PermissionGateFilter.permission("/api/v1/telemetry/latest/batch",true)).isEqualTo("telemetry.latest.read");
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        // OPERATOR 持有 alarm.ack：只读模式下 /alarms/ack 被拒只能是因为不可写
        var operator=new AuthorizedScope.Grant("OPERATOR","TENANT",null,null,PermissionCatalog.ROLES.get("OPERATOR").permissions());
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(operator),false));
        var chain=mock(FilterChain.class);
        var filter=new PermissionGateFilter(service,new ObjectMapper());
        var batch=new MockHttpServletRequest("POST","/api/v1/telemetry/latest/batch");
        filter.doFilter(batch,new MockHttpServletResponse(),chain);
        verify(chain,times(1)).doFilter(eq(batch),any());
        // 其他 POST 在只读模式下仍是写请求，拒绝
        var write=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST","/api/v1/alarms/ack"),write,chain);
        assertThat(write.getStatus()).isEqualTo(403);
    }
    /**
     * V0.6-B：单条告警候选人 GET 按写处理（alarm.ack）：只读模式持有权限时 403，没有 alarm.ack 时按资源 404，可写时放行；
     * 租户级候选人与我的待处理计数是集合读（alarm.read），只读模式照常放行。
     */
    @Test void alarmAssigneesGetIsWrite() throws Exception {
        assertThat(PermissionGateFilter.permission("/api/v1/alarms/assignees",true)).isEqualTo("alarm.read");
        assertThat(PermissionGateFilter.permission("/api/v1/alarms/mine/count",true)).isEqualTo("alarm.read");
        assertThat(PermissionGateFilter.permission("/api/v1/alarms/assign",false)).isEqualTo("alarm.ack");
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        var operator=new AuthorizedScope.Grant("OPERATOR","TENANT",null,null,PermissionCatalog.ROLES.get("OPERATOR").permissions());
        var viewer=new AuthorizedScope.Grant("VIEWER","TENANT",null,null,PermissionCatalog.ROLES.get("VIEWER").permissions());
        var chain=mock(FilterChain.class);
        var filter=new PermissionGateFilter(service,new ObjectMapper());
        // 只读模式：候选人 403，集合读放行
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(operator),false));
        var readOnly=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET","/api/v1/alarms/5/assignees"),readOnly,chain);
        assertThat(readOnly.getStatus()).isEqualTo(403);
        var tenantList=new MockHttpServletRequest("GET","/api/v1/alarms/assignees");
        filter.doFilter(tenantList,new MockHttpServletResponse(),chain);
        verify(chain).doFilter(eq(tenantList),any());
        var count=new MockHttpServletRequest("GET","/api/v1/alarms/mine/count");
        filter.doFilter(count,new MockHttpServletResponse(),chain);
        verify(chain).doFilter(eq(count),any());
        // 没有 alarm.ack：资源 404
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(viewer),true));
        var noAck=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET","/api/v1/alarms/5/assignees"),noAck,chain);
        assertThat(noAck.getStatus()).isEqualTo(404);
        // 可写且持有 alarm.ack：放行，请求范围的权限码是 alarm.ack
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(operator),true));
        var ok=new MockHttpServletRequest("GET","/api/v1/alarms/5/assignees");
        doAnswer(inv->{assertThat(AuthorizationContext.current().permission()).isEqualTo("alarm.ack");return null;})
                .when(chain).doFilter(eq(ok),any());
        filter.doFilter(ok,new MockHttpServletResponse(),chain);
        verify(chain).doFilter(eq(ok),any());
    }
    /** V0.6-A：范围设备统计按 device.read 进入。 */
    @Test void deviceStatsMapsToDeviceRead() {
        assertThat(PermissionGateFilter.permission("/api/v1/device-stats",true)).isEqualTo("device.read");
    }
    /** V0.6-B：设备导出按 device.read、告警导出按 alarm.read 进入；Key 恰好为 export 的设备仍是设备资源。 */
    @Test void exportsMapToReadPermissions() {
        assertThat(PermissionGateFilter.permission("/api/v1/device-exports",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/alarms/export",true)).isEqualTo("alarm.read");
        assertThat(PermissionGateFilter.permission("/api/v1/telemetry/history/export",true)).isEqualTo("telemetry.history.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/export",true)).isEqualTo("device.read");
        assertThat(PermissionGateFilter.permission("/api/v1/devices/export",false)).isEqualTo("device.manage");
    }
    /** V0.6-B：导出是集合入口，缺权限 403（不是告警详情的 404）。 */
    @Test void exportsWithoutPermissionAreForbiddenNotNotFound() throws Exception {
        var service=mock(AuthorizationService.class);
        var actor=actor();
        when(service.enforcing()).thenReturn(true);
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(),true));
        var chain=mock(FilterChain.class);
        var filter=new PermissionGateFilter(service,new ObjectMapper());
        for(String path:List.of("/api/v1/alarms/export","/api/v1/device-exports","/api/v1/telemetry/history/export")) {
            var response=new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET",path),response,chain);
            assertThat(response.getStatus()).as(path).isEqualTo(403);
        }
        verifyNoInteractions(chain);
    }
    /** V0.6-A：仪表盘 GET 为 dashboard.read，其余为 dashboard.manage；内置角色只读集合有 read，项目管理员及以上有 manage。 */
    @Test void dashboardsReadAndManageMapping() {
        assertThat(PermissionGateFilter.permission("/api/v1/dashboards",true)).isEqualTo("dashboard.read");
        assertThat(PermissionGateFilter.permission("/api/v1/dashboards/7",true)).isEqualTo("dashboard.read");
        assertThat(PermissionGateFilter.permission("/api/v1/dashboards",false)).isEqualTo("dashboard.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/dashboards/7",false)).isEqualTo("dashboard.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/dashboards/7/copy",false)).isEqualTo("dashboard.manage");
        assertThat(PermissionCatalog.ALL).contains("dashboard.read","dashboard.manage");
        for(String role:List.of("TENANT_OWNER","TENANT_ADMIN","PROJECT_ADMIN"))
            assertThat(PermissionCatalog.ROLES.get(role).permissions()).as(role).contains("dashboard.read","dashboard.manage");
        for(String role:List.of("OPERATOR","VIEWER")) {
            assertThat(PermissionCatalog.ROLES.get(role).permissions()).as(role).contains("dashboard.read");
            assertThat(PermissionCatalog.ROLES.get(role).permissions()).as(role).doesNotContain("dashboard.manage");
        }
    }
    /** V0.6-A：enforce 下无 dashboard.manage 时，单个仪表盘（含复制）越权 404，集合入口（创建）403。 */
    @Test void dashboardIdIsResource404() throws Exception {
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        var viewer=new AuthorizedScope.Grant("VIEWER","TENANT",null,null,PermissionCatalog.ROLES.get("VIEWER").permissions());
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(viewer),true));
        var chain=mock(FilterChain.class);
        var filter=new PermissionGateFilter(service,new ObjectMapper());
        for(String[] req:List.of(new String[]{"PUT","/api/v1/dashboards/5"},new String[]{"DELETE","/api/v1/dashboards/5"},
                new String[]{"POST","/api/v1/dashboards/5/copy"})) {
            var response=new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest(req[0],req[1]),response,chain);
            assertThat(response.getStatus()).as(req[0]+" "+req[1]).isEqualTo(404);
        }
        var create=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST","/api/v1/dashboards"),create,chain);
        assertThat(create.getStatus()).isEqualTo(403);
        verifyNoInteractions(chain);
        var read=new MockHttpServletRequest("GET","/api/v1/dashboards/5");
        filter.doFilter(read,new MockHttpServletResponse(),chain);
        verify(chain).doFilter(eq(read),any());
    }
    /** V0.6-C：报表计划 GET 为 report.read、其余 report.manage；内置角色只读集合有 read，项目管理员及以上有 manage。 */
    @Test void reportSchedulesReadAndManageMapping() {
        assertThat(PermissionGateFilter.permission("/api/v1/report-schedules",true)).isEqualTo("report.read");
        assertThat(PermissionGateFilter.permission("/api/v1/report-runs/9/file",true)).isEqualTo("report.read");
        assertThat(PermissionGateFilter.permission("/api/v1/report-schedules/7/runs",true)).isEqualTo("report.read");
        assertThat(PermissionGateFilter.permission("/api/v1/report-schedules",false)).isEqualTo("report.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/report-schedules/7/run",false)).isEqualTo("report.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/report-schedules/recipients",false)).isEqualTo("report.manage");
        assertThat(PermissionCatalog.ALL).contains("report.read","report.manage");
        for(String role:List.of("TENANT_OWNER","TENANT_ADMIN","PROJECT_ADMIN"))
            assertThat(PermissionCatalog.ROLES.get(role).permissions()).as(role).contains("report.read","report.manage");
        for(String role:List.of("OPERATOR","VIEWER")) {
            assertThat(PermissionCatalog.ROLES.get(role).permissions()).as(role).contains("report.read");
            assertThat(PermissionCatalog.ROLES.get(role).permissions()).as(role).doesNotContain("report.manage");
        }
    }
    /**
     * V0.6-C：enforce 下无 report.manage 时，单个计划越权 404，集合入口（创建）与收件人候选 403；
     * 收件人候选按写处理：只读模式持有权限时 403，可写时以 report.manage 放行。
     */
    @Test void reportScheduleGate() throws Exception {
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        var viewer=new AuthorizedScope.Grant("VIEWER","TENANT",null,null,PermissionCatalog.ROLES.get("VIEWER").permissions());
        var admin=new AuthorizedScope.Grant("TENANT_ADMIN","TENANT",null,null,PermissionCatalog.ROLES.get("TENANT_ADMIN").permissions());
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(viewer),true));
        var chain=mock(FilterChain.class);
        var filter=new PermissionGateFilter(service,new ObjectMapper());
        for(String[] req:List.of(new String[]{"PUT","/api/v1/report-schedules/5"},new String[]{"DELETE","/api/v1/report-schedules/5"},
                new String[]{"POST","/api/v1/report-schedules/5/run"},new String[]{"POST","/api/v1/report-schedules/5/enable"})) {
            var response=new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest(req[0],req[1]),response,chain);
            assertThat(response.getStatus()).as(req[0]+" "+req[1]).isEqualTo(404);
        }
        for(String[] req:List.of(new String[]{"POST","/api/v1/report-schedules"},new String[]{"GET","/api/v1/report-schedules/recipients"})) {
            var response=new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest(req[0],req[1]),response,chain);
            assertThat(response.getStatus()).as(req[0]+" "+req[1]).isEqualTo(403);
        }
        verifyNoInteractions(chain);
        var read=new MockHttpServletRequest("GET","/api/v1/report-schedules/5/runs");
        filter.doFilter(read,new MockHttpServletResponse(),chain);
        verify(chain).doFilter(eq(read),any());
        // 只读模式：管理员的收件人候选 403
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(admin),false));
        var readOnly=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET","/api/v1/report-schedules/recipients"),readOnly,chain);
        assertThat(readOnly.getStatus()).isEqualTo(403);
        // 可写：放行，权限码 report.manage
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(admin),true));
        var ok=new MockHttpServletRequest("GET","/api/v1/report-schedules/recipients");
        doAnswer(inv->{assertThat(AuthorizationContext.current().permission()).isEqualTo("report.manage");return null;})
                .when(chain).doFilter(eq(ok),any());
        filter.doFilter(ok,new MockHttpServletResponse(),chain);
        verify(chain).doFilter(eq(ok),any());
    }
    /** API 密钥管理（V0.7-A）：集合与单个密钥读写同码 apikey.manage。 */
    @Test void apiKeyPathsMapToApiKeyManage() {
        assertThat(PermissionGateFilter.permission("/api/v1/api-keys",true)).isEqualTo("apikey.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/api-keys",false)).isEqualTo("apikey.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/api-keys/5/revoke",false)).isEqualTo("apikey.manage");
        assertThat(PermissionGateFilter.permission("/api/v1/api-keys/5/calls",true)).isEqualTo("apikey.manage");
    }
    /** 网关拒绝的 problem 都带稳定错误码（V0.7-A 终审）：集合入口 403 FORBIDDEN、资源越权 404 NOT_FOUND、异常自带的码原样透传。 */
    @Test void deniedProblemsCarryStableCode() throws Exception {
        var actor=actor();
        var service=mock(AuthorizationService.class);
        when(service.enforcing()).thenReturn(true);
        when(service.resolve(actor)).thenReturn(new AuthorizedScope(1L,List.of(),true));
        var mapper=org.springframework.http.converter.json.Jackson2ObjectMapperBuilder.json().build();
        var filter=new PermissionGateFilter(service,mapper);
        var forbidden=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET","/api/v1/devices"),forbidden,mock(FilterChain.class));
        assertThat(forbidden.getStatus()).isEqualTo(403);
        var body=mapper.readTree(forbidden.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(body.path("code").asText()).isEqualTo("FORBIDDEN");
        assertThat(body.path("detail").asText()).isEqualTo("无权限");
        var notFound=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET","/api/v1/devices/dk-1"),notFound,mock(FilterChain.class));
        assertThat(notFound.getStatus()).isEqualTo(404);
        assertThat(mapper.readTree(notFound.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).path("code").asText()).isEqualTo("NOT_FOUND");
        assertThat(PermissionGateFilter.problemCode(dev.conduit.server.web.ApiException.legacy(org.springframework.http.HttpStatus.FORBIDDEN,"x","CUSTOM_CODE"))).isEqualTo("CUSTOM_CODE");
        assertThat(PermissionGateFilter.problemCode(dev.conduit.server.web.ApiException.legacy(org.springframework.http.HttpStatus.CONFLICT,"x"))).isNull();
    }
}
