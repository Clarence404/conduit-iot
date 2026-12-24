package dev.conduit.server.organization;

import dev.conduit.server.web.Texts;
import dev.conduit.server.tenant.TenantContext;
import org.springframework.stereotype.Service;

/** 为新租户创建兼容旧设备 API 的默认项目和默认站点；名称按创建时的请求语言，之后可由用户修改。 */
@Service
public class OrganizationProvisioner {
    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final Texts texts;

    public OrganizationProvisioner(ProjectMapper projects, SiteMapper sites, Texts texts) {
        this.texts = texts;
        this.projects = projects;
        this.sites = sites;
    }

    public void provision(long tenantId) {
        TenantContext.runAs(tenantId, () -> {
            Project project = new Project();
            project.setCode("default");
            project.setName(texts.current().get("message.organization.defaultProject"));
            project.setStatus("ACTIVE");
            project.setIsDefault(true);
            projects.insert(project);

            Site site = new Site();
            site.setProjectId(project.getId());
            site.setCode("default");
            site.setName(texts.current().get("message.organization.defaultSite"));
            site.setTimezone("Asia/Shanghai");
            site.setStatus("ACTIVE");
            site.setIsDefault(true);
            sites.insert(site);
        });
    }
}
