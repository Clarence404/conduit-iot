package dev.conduit.server.batch;

import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.AuthorizedScope;
import dev.conduit.server.authorization.PermissionCatalog;
import dev.conduit.server.batch.BatchJobDtos.TargetRequest;
import dev.conduit.server.batch.BatchTargetResolver.TargetScope;
import dev.conduit.server.device.Device;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 圈选（{@link BatchTargetResolver}）在真实数据库上的表现：按项目 / 站点 / 资产（含子资产）/ 全租户取设备，
 * 排除停用设备与其他产品；enforce 授权上下文下按 device.command 范围过滤、圈选对象不在 batch.manage 范围内 404；
 * 来源任务只取 FAILED / UNKNOWN 且仍启用的设备。
 * <p>每个测试用独立租户：项目 P（站点 S1、S2），S1 内资产树 A1 → A2 → A3 与独立的 A4；
 * 产品 X 的设备 d1(S1/A1)、d2(S1/A3)、d3(S1/A4)、d4(S2)、d5(S1/A2，停用)、d6(默认站点)，另一个产品 Y 的设备 y1(S1)。
 */
class BatchTargetResolverIT extends IntegrationTestBase {

    @Autowired
    BatchTargetResolver resolver;

    @Autowired
    ProductMapper products;

    private long tenant;
    private long project;
    private long s1;
    private long s2;
    private long a1;
    private long a2;
    private long a3;
    private long a4;
    private long productX;
    private String projectCode;

    @BeforeEach
    void setUp() {
        tenant = createTenant("bt-");
        projectCode = unique("p");
        project = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '圈选项目') returning id",
                Long.class, tenant, projectCode);
        s1 = site("一号站");
        s2 = site("二号站");
        a1 = asset(s1, null, "一号箱变");
        a2 = asset(s1, a1, "一号逆变室");
        a3 = asset(s1, a2, "一号机柜");
        a4 = asset(s1, null, "二号箱变");
        productX = product("圈选产品");
        long productY = product("其他产品");
        long defaultSite = jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenant);
        device(productX, s1, a1, "d1", "ENABLED");
        device(productX, s1, a3, "d2", "ENABLED");
        device(productX, s1, a4, "d3", "ENABLED");
        device(productX, s2, null, "d4", "ENABLED");
        device(productX, s1, a2, "d5", "DISABLED");
        device(productX, defaultSite, null, "d6", "ENABLED");
        device(productY, s1, null, "y1", "ENABLED");
        TenantContext.set(tenant);
    }

    @AfterEach
    void clearAuthorization() {
        AuthorizationContext.clear();
    }

    private long site(String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, unique("s"), name);
    }

    private long asset(long site, Long parent, String name) {
        return jdbc.queryForObject("insert into asset (tenant_id, site_id, parent_id, code, name) values (?, ?, ?, ?, ?) returning id",
                Long.class, tenant, site, parent, unique("a"), name);
    }

    private long product(String name) {
        return jdbc.queryForObject("insert into product (tenant_id, product_key, name) values (?, ?, ?) returning id",
                Long.class, tenant, unique("pk"), name);
    }

    /** 设备 Key 为「租户编码前缀 + 标签」，便于按标签断言。 */
    private void device(long product, long site, Long asset, String label, String status) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, asset_id, device_key, name, secret_hash, secret_salt, status) "
                        + "values (?, ?, ?, ?, ?, ?, repeat('0', 64), repeat('0', 32), ?)",
                tenant, product, site, asset, key(label), "设备 " + label, status);
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private Product productX() {
        return products.selectById(productX);
    }

    private List<String> labels(TargetScope scope) {
        List<Device> list = resolver.devices(productX(), scope, "device.command");
        assertThat(resolver.count(productX(), scope, "device.command")).isEqualTo(list.size());
        return list.stream().map(d -> d.getDeviceKey().substring(d.getDeviceKey().indexOf('-') + 1)).toList();
    }

    private static TargetRequest project(long id) {
        return new TargetRequest(id, null, null, null, null, null, null, null);
    }

    private static TargetRequest site(Long id) {
        return new TargetRequest(null, null, id, null, null, null, null, null);
    }

    private static TargetRequest asset(Long id) {
        return new TargetRequest(null, null, null, null, id, null, null, null);
    }

    private static TargetRequest fromJob(long id, List<String> states) {
        return new TargetRequest(null, null, null, null, null, null, id, states);
    }

    @Test
    void projectSiteAssetAndTenantSelection() {
        TargetScope byProject = resolver.resolve(productX(), project(project));
        assertThat(byProject.scopeProjectId()).isEqualTo(project);
        assertThat(byProject.scopeSiteId()).isNull();
        assertThat(labels(byProject)).containsExactly("d1", "d2", "d3", "d4");

        // 编码同样可用
        TargetScope byCode = resolver.resolve(productX(), new TargetRequest(null, projectCode, null, null, null, null, null, null));
        assertThat(labels(byCode)).containsExactly("d1", "d2", "d3", "d4");

        TargetScope bySite = resolver.resolve(productX(), site(s2));
        assertThat(bySite.scopeProjectId()).isEqualTo(project);
        assertThat(bySite.scopeSiteId()).isEqualTo(s2);
        assertThat(labels(bySite)).containsExactly("d4");

        // 资产含全部子资产（A1 → A2 → A3），停用的 d5 与兄弟资产 A4 上的 d3 不在内；范围取资产所属站点
        TargetScope byAsset = resolver.resolve(productX(), asset(a1));
        assertThat(byAsset.scopeSiteId()).isEqualTo(s1);
        assertThat(byAsset.scopeProjectId()).isEqualTo(project);
        assertThat(byAsset.snapshot().get("assetId").asLong()).isEqualTo(a1);
        assertThat(labels(byAsset)).containsExactly("d1", "d2");
        assertThat(labels(resolver.resolve(productX(), asset(a2)))).containsExactly("d2");

        TargetScope tenantWide = resolver.resolve(productX(), null);
        assertThat(tenantWide.scopeProjectId()).isNull();
        assertThat(labels(tenantWide)).containsExactly("d1", "d2", "d3", "d4", "d6");
        assertThat(resolver.sample(productX(), tenantWide, 2, "device.command")).extracting(Device::getDeviceKey)
                .containsExactly(key("d1"), key("d2"));
    }

    @Test
    void malformedOrMissingTargetsAreRejected() {
        assertThatThrownBy(() -> resolver.resolve(productX(), new TargetRequest(project, null, s1, null, null, null, null, null)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> resolver.resolve(productX(), new TargetRequest(project, projectCode, null, null, null, null, null, null)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> resolver.resolve(productX(), site(-1L)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        // 其他租户的资产按不存在处理
        long other = createTenant("bt-");
        long otherSite = jdbc.queryForObject("select id from site where tenant_id = ?", Long.class, other);
        long foreignAsset = jdbc.queryForObject("insert into asset (tenant_id, site_id, code, name) values (?, ?, ?, '外租户资产') returning id",
                Long.class, other, otherSite, unique("a"));
        assertThatThrownBy(() -> resolver.resolve(productX(), asset(foreignAsset)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    private static AuthorizedScope.Grant grant(String role, String scope, Long project, Long site) {
        return new AuthorizedScope.Grant(role, scope, project, site, PermissionCatalog.ROLES.get(role).permissions());
    }

    @Test
    void enforcedScopeFiltersByDeviceCommandAndRequiresBatchManage() {
        // 在项目上能管理批量任务，但只在 S2 上能下发指令：项目圈选只剩 d4
        var manager = new AuthorizedScope.Grant("CUSTOM_BATCH", "PROJECT", project, null,
                Set.of("batch.read", "batch.manage", "project.read", "site.read", "asset.read"));
        AuthorizationContext.set(new AuthorizedScope(tenant, List.of(manager, grant("OPERATOR", "SITE", project, s2)), true),
                BatchAccess.MANAGE);
        assertThat(labels(resolver.resolve(productX(), project(project)))).containsExactly("d4");
        assertThat(labels(resolver.resolve(productX(), asset(a1)))).isEmpty();
        // 全租户须租户级 batch.manage
        assertThatThrownBy(() -> resolver.resolve(productX(), null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        // 授权上下文恢复为 batch.manage
        assertThat(AuthorizationContext.current().permission()).isEqualTo(BatchAccess.MANAGE);

        // 项目管理员在别的项目：本项目、站点、资产都 404
        long otherProject = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '别的项目') returning id",
                Long.class, tenant, unique("p"));
        AuthorizationContext.set(new AuthorizedScope(tenant, List.of(grant("PROJECT_ADMIN", "PROJECT", otherProject, null)), true),
                BatchAccess.MANAGE);
        for (TargetRequest t : List.of(project(project), site(s1), asset(a1))) {
            assertThatThrownBy(() -> resolver.resolve(productX(), t)).as(String.valueOf(t))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        }
        // 只在站点上有 batch.manage 不能圈整个项目
        AuthorizationContext.set(new AuthorizedScope(tenant, List.of(new AuthorizedScope.Grant("CUSTOM_SITE", "SITE", project, s1,
                Set.of("batch.read", "batch.manage", "device.command", "site.read", "asset.read", "project.read"))), true),
                BatchAccess.MANAGE);
        assertThatThrownBy(() -> resolver.resolve(productX(), project(project)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThat(labels(resolver.resolve(productX(), site(s1)))).containsExactly("d1", "d2", "d3");
    }

    @Test
    void rotateTargetsFilteredBySecretRotate() {
        // 项目上能管理批量任务；S1 只有 device.command，S2 只有 device.secret.rotate
        var manager = new AuthorizedScope.Grant("CUSTOM_BATCH", "PROJECT", project, null,
                Set.of("batch.read", "batch.manage", "project.read", "site.read", "asset.read"));
        var commandOnly = new AuthorizedScope.Grant("CUSTOM_CMD", "SITE", project, s1, Set.of("device.command"));
        var rotateOnly = new AuthorizedScope.Grant("CUSTOM_ROT", "SITE", project, s2, Set.of("device.secret.rotate"));
        AuthorizationContext.set(new AuthorizedScope(tenant, List.of(manager, commandOnly, rotateOnly), true),
                BatchAccess.MANAGE);
        TargetScope scope = resolver.resolve(productX(), project(project));
        String rotate = BatchJobType.ROTATE_SECRET.targetPermission();

        assertThat(resolver.count(productX(), scope, rotate)).isEqualTo(1);
        assertThat(resolver.devices(productX(), scope, rotate)).extracting(Device::getDeviceKey)
                .containsExactly(key("d4"));
        assertThat(resolver.sample(productX(), scope, 5, rotate)).extracting(Device::getDeviceKey)
                .containsExactly(key("d4"));
        assertThat(resolver.count(productX(), scope, "device.command")).isEqualTo(3);
        // 已退役设备不在圈选内
        jdbc.update("update device set status = 'RETIRED' where device_key = ?", key("d4"));
        assertThat(resolver.count(productX(), scope, rotate)).isZero();
        // 授权上下文恢复为 batch.manage
        assertThat(AuthorizationContext.current().permission()).isEqualTo(BatchAccess.MANAGE);
    }

    private long sourceJob(long product) {
        return jdbc.queryForObject("""
                insert into batch_job (tenant_id, name, type, product_id, product_key, payload, scope_project_id, total,
                                       deadline, tracking_until, state, run_as_user_id)
                select ?, '来源任务', 'SET_DESIRED', id, product_key, '{"desired":{}}'::jsonb, ?, 4,
                       now(), now() + interval '10 minutes', 'COMPLETED', 1
                from product where id = ?
                returning id
                """, Long.class, tenant, project, product);
    }

    private void item(long job, String label, int seq, String state) {
        jdbc.update("insert into batch_job_item (job_id, tenant_id, device_id, device_key, seq, state) "
                        + "select ?, ?, id, device_key, ?, ? from device where device_key = ?",
                job, tenant, seq, state, key(label));
    }

    @Test
    void fromJobTakesOnlyFailedAndUnknownStillEnabledDevices() {
        long job = sourceJob(productX);
        item(job, "d1", 1, "FAILED");
        item(job, "d2", 2, "UNKNOWN");
        item(job, "d3", 3, "SUCCEEDED");
        item(job, "d5", 4, "FAILED");

        TargetScope all = resolver.resolve(productX(), fromJob(job, null));
        assertThat(all.scopeProjectId()).isEqualTo(project);
        assertThat(all.snapshot().get("fromJobId").asLong()).isEqualTo(job);
        assertThat(labels(all)).containsExactly("d1", "d2");
        assertThat(labels(resolver.resolve(productX(), fromJob(job, List.of("FAILED"))))).containsExactly("d1");
        assertThatThrownBy(() -> resolver.resolve(productX(), fromJob(job, List.of("SUCCEEDED"))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));

        long productY = jdbc.queryForObject("select product_id from device where device_key = ?", Long.class, key("y1"));
        long otherJob = sourceJob(productY);
        assertThatThrownBy(() -> resolver.resolve(productX(), fromJob(otherJob, null)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> resolver.resolve(productX(), fromJob(-1, null)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }
}
