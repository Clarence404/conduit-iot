package dev.conduit.server.tenant;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 架构测试：租户拦截器豁免只能存在于唯一受控的 tenant.system 包。 */
class InterceptorIgnoreArchitectureTest {

    /** 只要提到注解名就算，包括写全名的 {@code @com.baomidou…InterceptorIgnore}。 */
    @Test
    void interceptorIgnoreOnlyExistsInSystemPackage() throws IOException {
        Path module = Path.of(System.getProperty("user.dir"));
        Path source = Files.isDirectory(module.resolve("src/main/java"))
                ? module.resolve("src/main/java") : module.resolve("conduit-server/src/main/java");
        try (var files = Files.walk(source)) {
            List<String> violations = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> read(p).contains("InterceptorIgnore"))
                    .filter(p -> !read(p).contains("package dev.conduit.server.tenant.system;"))
                    .map(source::relativize)
                    .map(Path::toString)
                    .toList();
            assertThat(violations)
                    .withFailMessage("跨租户查询必须放入 tenant.system 包，并经 TenantContext.callAsSystem 调用: %s",
                            violations)
                    .isEmpty();
        }
    }

    /** 仪表盘 Mapper 受租户拦截器过滤（V0.6-A spec 5.1）：不在 tenant.system 包、不带豁免注解，dashboard 表不在免过滤表清单。 */
    @Test
    void dashboardMapperIsTenantFiltered() {
        Path source = mainSource();
        Path mapper = source.resolve("dev/conduit/server/dashboard/DashboardMapper.java");
        assertThat(mapper).exists();
        String text = read(mapper);
        assertThat(text).contains("package dev.conduit.server.dashboard;").doesNotContain("@InterceptorIgnore");
        String config = read(source.resolve("dev/conduit/server/config/MybatisPlusConfig.java"));
        assertThat(config).doesNotContain("\"dashboard\"");
    }

    private static Path mainSource() {
        Path module = Path.of(System.getProperty("user.dir"));
        return Files.isDirectory(module.resolve("src/main/java"))
                ? module.resolve("src/main/java") : module.resolve("conduit-server/src/main/java");
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取源码: " + path, e);
        }
    }
}
