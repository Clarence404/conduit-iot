package dev.conduit.server.organization;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import dev.conduit.server.authorization.AuthorizationMapper;
import dev.conduit.server.dashboard.DashboardMapper;
import dev.conduit.server.report.ReportScheduleMapper;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.web.ApiException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import dev.conduit.server.web.TestErrorMessages;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.Serializable;
import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 删除项目 / 站点的仪表盘引用兜底（V0.6-A spec 5.1）：先查引用数为 0，删除时却撞上范围外键（并发新建了引用），
 * 同样翻译为 409 {@code SCOPE_IN_USE}；其他完整性错误原样抛出。
 */
class OrganizationServiceTest {

    private ProjectMapper projects;
    private SiteMapper sites;
    private DashboardMapper dashboards;
    private ReportScheduleMapper reports;
    private OrganizationService service;

    @BeforeEach
    void setUp() {
        // Lambda 条件需要实体的表信息缓存（不起 Spring 时手工初始化）
        for (Class<?> entity : new Class<?>[]{Project.class, Site.class, Asset.class, Device.class}) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), entity);
        }
        projects = mock(ProjectMapper.class);
        sites = mock(SiteMapper.class);
        dashboards = mock(DashboardMapper.class);
        reports = mock(ReportScheduleMapper.class);
        service = new OrganizationService(mock(CustomerMapper.class), projects, sites, mock(AssetMapper.class),
                mock(DeviceMapper.class), dashboards, reports,
                mock(dev.conduit.server.webhook.WebhookMapper.class),
                mock(dev.conduit.server.forward.DataForwardMapper.class), Clock.systemUTC());
        ReflectionTestUtils.setField(service, "authorizations", mock(AuthorizationMapper.class));
    }

    @Test
    void projectDashboardForeignKeyIsScopeInUse() {
        Project p = new Project();
        p.setId(10L);
        p.setCode("p-race");
        p.setIsDefault(false);
        when(projects.selectOne(any())).thenReturn(p);
        when(dashboards.countByProject(10L)).thenReturn(0L, 1L);
        doThrow(new DataIntegrityViolationException(
                "update or delete on table \"project\" violates foreign key constraint \"fk_dashboard_project\""))
                .when(projects).deleteById((Serializable) 10L);

        assertThatThrownBy(() -> service.deleteProject("p-race")).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(e.code()).isEqualTo("SCOPE_IN_USE");
            assertThat(TestErrorMessages.zh(e)).isEqualTo("有 1 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除");
        });
    }

    @Test
    void siteDashboardForeignKeyIsScopeInUse() {
        Site s = new Site();
        s.setId(20L);
        s.setCode("s-race");
        s.setIsDefault(false);
        when(sites.selectOne(any())).thenReturn(s);
        when(dashboards.countBySite(20L)).thenReturn(0L, 3L);
        doThrow(new DataIntegrityViolationException("violates foreign key constraint \"fk_dashboard_site\""))
                .when(sites).deleteById((Serializable) 20L);

        assertThatThrownBy(() -> service.deleteSite("s-race")).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("SCOPE_IN_USE");
            assertThat(TestErrorMessages.zh(e)).isEqualTo("有 3 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除");
        });
    }

    @Test
    void reportScheduleForeignKeyIsScopeInUse() {
        Site s = new Site();
        s.setId(22L);
        s.setCode("s-report");
        s.setIsDefault(false);
        when(sites.selectOne(any())).thenReturn(s);
        when(dashboards.countBySite(22L)).thenReturn(0L, 1L);
        when(reports.countBySite(22L)).thenReturn(0L, 2L);
        doThrow(new DataIntegrityViolationException("violates foreign key constraint \"fk_report_schedule_site\""))
                .when(sites).deleteById((Serializable) 22L);

        assertThatThrownBy(() -> service.deleteSite("s-report")).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("SCOPE_IN_USE");
            assertThat(TestErrorMessages.zh(e)).isEqualTo("有 3 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除");
        });
    }

    @Test
    void projectReportReferencesBlockDelete() {
        Project p = new Project();
        p.setId(11L);
        p.setCode("p-report");
        p.setIsDefault(false);
        when(projects.selectOne(any())).thenReturn(p);
        when(reports.countByProject(11L)).thenReturn(2L);

        assertThatThrownBy(() -> service.deleteProject("p-report")).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("SCOPE_IN_USE");
            assertThat(TestErrorMessages.zh(e)).isEqualTo("有 2 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除");
        });
    }

    @Test
    void otherIntegrityErrorsPropagate() {
        Site s = new Site();
        s.setId(21L);
        s.setCode("s-other");
        s.setIsDefault(false);
        when(sites.selectOne(any())).thenReturn(s);
        DataIntegrityViolationException other = new DataIntegrityViolationException("violates foreign key constraint \"fk_x\"");
        doThrow(other).when(sites).deleteById((Serializable) 21L);

        assertThatThrownBy(() -> service.deleteSite("s-other")).isSameAs(other);
    }
}
