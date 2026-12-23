package dev.conduit.server.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.conduit.server.config.I18nConfig;
import dev.conduit.server.product.ProductDtos;
import jakarta.validation.Valid;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.annotation.Validated;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.time.Clock;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link GlobalExceptionHandler}：独立装配 MockMvc 与测试控制器，按 Accept-Language 生成中英文 detail、
 * 每个错误都带 code，并覆盖 Spring MVC 自带错误、数据库冲突与兜底 500。
 */
class GlobalExceptionHandlerTest {

    private MockMvc mvc;
    private ListAppender<ILoggingEvent> logs;
    private Logger logger;
    private ListAppender<ILoggingEvent> handlerLogs;
    private Logger handlerLogger;
    private GlobalExceptionHandler handler;

    @BeforeEach
    void setUp() {
        // 正式目录 + 测试键（测试键不进正式目录）
        StaticMessageSource test = new StaticMessageSource();
        test.setAlwaysUseMessageFormat(true);
        test.addMessage("error.DEMO_CODE", ConduitLocaleResolver.ZH_CN, "演示冲突");
        test.addMessage("error.DEMO_CODE", ConduitLocaleResolver.EN, "Demo conflict");
        test.addMessage("error.DEMO_CODE.withArgs", ConduitLocaleResolver.ZH_CN, "名称 {0} 超过上限 {1}");
        test.addMessage("error.DEMO_CODE.withArgs", ConduitLocaleResolver.EN, "Name {0} exceeds the limit of {1}");
        test.setParentMessageSource(TestErrorMessages.catalog());
        ErrorMessages messages = new ErrorMessages(test, Clock.systemUTC());

        LocalValidatorFactoryBean validator = new I18nConfig().defaultValidator(TestErrorMessages.catalog());
        validator.afterPropertiesSet();

        // @Validated 控制器：与生产相同，由 AOP（MethodValidationInterceptor）做方法校验，失败抛 ConstraintViolationException
        ProxyFactory proxy = new ProxyFactory(new ValidatedController());
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new MethodValidationInterceptor((jakarta.validation.Validator) validator));

        mvc = MockMvcBuilders.standaloneSetup(new DemoController(), proxy.getProxy(), new BuiltInValidationController())
                .setControllerAdvice(new GlobalExceptionHandler(messages))
                .setLocaleResolver(new ConduitLocaleResolver())
                .setValidator(validator)
                .build();

        logger = (Logger) LoggerFactory.getLogger(ErrorMessages.class);
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        handlerLogs = new ListAppender<>();
        handlerLogs.start();
        handlerLogger.addAppender(handlerLogs);
        handler = new GlobalExceptionHandler(messages);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        handlerLogger.detachAppender(handlerLogs);
        LocaleContextHolder.resetLocaleContext();
    }

    private ResultActions zh(MockHttpServletRequestBuilder req) throws Exception {
        return mvc.perform(req);
    }

    private ResultActions en(MockHttpServletRequestBuilder req) throws Exception {
        return mvc.perform(req.header("Accept-Language", "en-US,en;q=0.9"));
    }

    @Test
    void apiExceptionZhAndEn() throws Exception {
        zh(get("/demo/api")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEMO_CODE"))
                .andExpect(jsonPath("$.detail").value("演示冲突"));
        en(get("/demo/api")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEMO_CODE"))
                .andExpect(jsonPath("$.detail").value("Demo conflict"));
    }

    @Test
    void variantAndArgs() throws Exception {
        // 数字参数不加千分位
        zh(get("/demo/variant")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("DEMO_CODE"))
                .andExpect(jsonPath("$.detail").value("名称 it's 超过上限 10000"));
        en(get("/demo/variant"))
                .andExpect(jsonPath("$.detail").value("Name it's exceeds the limit of 10000"));
    }

    @Test
    void missingKeyFallsBackToCode() throws Exception {
        zh(get("/demo/missing")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NO_SUCH_CODE"))
                .andExpect(jsonPath("$.detail").value("NO_SUCH_CODE"));
        en(get("/demo/missing")).andExpect(jsonPath("$.detail").value("NO_SUCH_CODE"));
        long warns = logs.list.stream()
                .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                .filter(e -> e.getFormattedMessage().contains("NO_SUCH_CODE"))
                .count();
        assertThat(warns).isEqualTo(1);
    }

    @Test
    void propertiesKept() throws Exception {
        zh(get("/demo/props")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEMO_CODE"))
                .andExpect(jsonPath("$.version").value(3));
    }

    @Test
    void integrityAndDuplicate() throws Exception {
        zh(get("/demo/integrity")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.detail").value("操作与现有数据冲突"));
        en(get("/demo/integrity")).andExpect(jsonPath("$.detail").value("The operation conflicts with existing data"));
        zh(get("/demo/duplicate")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.detail").value("资源已存在"));
        en(get("/demo/duplicate")).andExpect(jsonPath("$.detail").value("Resource already exists"));
    }

    @Test
    void multipartTooLarge() throws Exception {
        zh(get("/demo/multipart")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("FILE_TOO_LARGE"))
                .andExpect(jsonPath("$.detail").value("上传文件过大：固件包不能超过 64 MiB，CSV 不能超过 1 MiB"));
        en(get("/demo/multipart")).andExpect(jsonPath("$.detail")
                .value("Upload too large: firmware packages are limited to 64 MiB and CSV files to 1 MiB"));
    }

    @Test
    void beanValidation() throws Exception {
        zh(post("/demo/user").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("username"))
                .andExpect(jsonPath("$.detail").value(startsWith("username：")))
                .andExpect(jsonPath("$.detail").value(containsString("不能为空")));
        en(post("/demo/user").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("username"))
                .andExpect(jsonPath("$.detail").value(startsWith("username: ")))
                .andExpect(jsonPath("$.detail").value(containsString("must not be blank")));
    }

    /**
     * 内建约束的消息全部来自错误目录：部署主机 JVM 缺省语言为中文时，英文请求也得到英文（Hibernate 自带消息包按 JVM
     * 缺省语言回落，不走目录时英文请求会拿到中文）；反之中文请求得到中文。
     */
    @Test
    void builtInConstraintMessagesIgnoreJvmDefaultLocale() throws Exception {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
            en(post("/demo/login").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"\",\"password\":\"x\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                    .andExpect(jsonPath("$.path").value("username"))
                    .andExpect(jsonPath("$.detail").value("username: must not be blank"));
            en(get("/validated/page").param("page", "0"))
                    .andExpect(jsonPath("$.detail").value("page: must be greater than or equal to 1"));
            en(get("/builtin/size").param("size", "500"))
                    .andExpect(jsonPath("$.detail").value("size: must be less than or equal to 100"));
            Locale.setDefault(Locale.ENGLISH);
            zh(post("/demo/login").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"u\",\"password\":\" \"}"))
                    .andExpect(jsonPath("$.path").value("password"))
                    .andExpect(jsonPath("$.detail").value("password：不能为空"));
            zh(get("/builtin/size").param("size", "500"))
                    .andExpect(jsonPath("$.detail").value("size：最大不能超过100"));
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void customValidationMessageLocalized() throws Exception {
        String body = "{\"name\":\"产品\",\"nodeType\":\"X\"}";
        en(post("/demo/product").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("nodeType"))
                .andExpect(jsonPath("$.detail").value("nodeType: nodeType must be DIRECT or GATEWAY"));
        zh(post("/demo/product").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.detail").value("nodeType：nodeType 只能是 DIRECT 或 GATEWAY"));
    }

    @Test
    void unreadableBody() throws Exception {
        zh(post("/demo/typed").contentType(MediaType.APPLICATION_JSON).content("not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.detail").value("请求体格式不正确"));
        en(post("/demo/typed").contentType(MediaType.APPLICATION_JSON).content("not json"))
                .andExpect(jsonPath("$.detail").value("Malformed request body"));
        zh(post("/demo/typed").contentType(MediaType.APPLICATION_JSON).content("{\"count\":\"abc\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("count"))
                .andExpect(jsonPath("$.detail").value("count 的类型不正确"));
        en(post("/demo/typed").contentType(MediaType.APPLICATION_JSON).content("{\"inner\":{\"count\":\"abc\"}}"))
                .andExpect(jsonPath("$.path").value("inner.count"))
                .andExpect(jsonPath("$.detail").value("inner.count has an invalid type"));
    }

    @Test
    void missingAndMistypedParam() throws Exception {
        zh(get("/demo/param")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("page"))
                .andExpect(jsonPath("$.detail").value("缺少参数 page"));
        en(get("/demo/param")).andExpect(jsonPath("$.detail").value("Missing parameter page"));
        zh(get("/demo/param").param("page", "x")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("page"))
                .andExpect(jsonPath("$.detail").value("参数 page 的值不合法"));
        en(get("/demo/param").param("page", "x"))
                .andExpect(jsonPath("$.detail").value("Invalid value for parameter page"));
    }

    @Test
    void springDefaultsGetCodes() throws Exception {
        zh(post("/demo/api")).andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"))
                .andExpect(jsonPath("$.detail").value("不支持该请求方法"));
        en(post("/demo/api")).andExpect(jsonPath("$.detail").value("Request method not supported"));
        zh(get("/demo/nowhere")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("资源不存在"));
        en(get("/demo/nowhere")).andExpect(jsonPath("$.detail").value("Resource not found"));
    }

    /** 全部 MVC 错误响应的内容类型一致为 application/problem+json;charset=UTF-8（与过滤器层 ProblemWriter 相同），不论 Accept。 */
    @Test
    void problemContentTypeConsistent() throws Exception {
        String[] paths = {"/demo/api", "/demo/integrity", "/demo/multipart", "/demo/param", "/demo/boom", "/demo/nowhere"};
        for (String path : paths) {
            for (String accept : new String[] {null, "application/json", "*/*", "text/csv"}) {
                MockHttpServletRequestBuilder req = get(path);
                if (accept != null) {
                    req.header(HttpHeaders.ACCEPT, accept);
                }
                zh(req).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string(HttpHeaders.CONTENT_TYPE, "application/problem+json;charset=UTF-8"));
            }
        }
        zh(post("/demo/user").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string(HttpHeaders.CONTENT_TYPE, "application/problem+json;charset=UTF-8"));
        zh(post("/demo/api"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string(HttpHeaders.CONTENT_TYPE, "application/problem+json;charset=UTF-8"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .exists(HttpHeaders.ALLOW));
        // 中文 detail 按 UTF-8 写出
        byte[] body = zh(get("/demo/api")).andReturn().getResponse().getContentAsByteArray();
        assertThat(new String(body, java.nio.charset.StandardCharsets.UTF_8)).contains("演示冲突");
    }

    @Test
    void unexpectedException() throws Exception {
        zh(get("/demo/boom")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.detail").value("服务器内部错误"))
                .andExpect(jsonPath("$.detail").value(not(containsString("secret"))));
        en(get("/demo/boom")).andExpect(jsonPath("$.detail").value("Internal server error"));
    }

    @Test
    void constraintViolationFromValidatedController() throws Exception {
        zh(get("/validated/page").param("page", "0")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("page"))
                .andExpect(jsonPath("$.detail").value(startsWith("page：")))
                .andExpect(jsonPath("$.detail").value(containsString("1")));
        en(get("/validated/page").param("page", "0")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("page"))
                .andExpect(jsonPath("$.detail").value("page: must be greater than or equal to 1"));
    }

    @Test
    void handlerMethodValidation() throws Exception {
        zh(get("/builtin/size").param("size", "500")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("size"))
                .andExpect(jsonPath("$.detail").value(startsWith("size：")))
                .andExpect(jsonPath("$.detail").value(containsString("100")));
        en(get("/builtin/size").param("size", "500")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("size"))
                .andExpect(jsonPath("$.detail").value("size: must be less than or equal to 100"));
    }

    @Test
    void emptyValidationResultsFallBackToBadRequest() throws Exception {
        LocaleContextHolder.setLocale(ConduitLocaleResolver.EN);
        ProblemDetail cv = (ProblemDetail) handler
                .handleConstraintViolation(new ConstraintViolationException(java.util.Set.of())).getBody();
        assertThat(cv.getStatus()).isEqualTo(400);
        assertThat(cv.getProperties()).containsEntry("code", "BAD_REQUEST").doesNotContainKey("path");
        assertThat(cv.getDetail()).isEqualTo("Invalid request");

        // Spring 的构造器拒绝空结果，用 mock 覆盖防御分支
        HandlerMethodValidationException empty = org.mockito.Mockito.mock(HandlerMethodValidationException.class);
        org.mockito.Mockito.when(empty.getParameterValidationResults()).thenReturn(java.util.List.of());
        ProblemDetail hm = (ProblemDetail) handler.handleHandlerMethodValidationException(empty, new HttpHeaders(),
                HttpStatus.BAD_REQUEST, new ServletWebRequest(new MockHttpServletRequest())).getBody();
        assertThat(hm.getProperties()).containsEntry("code", "BAD_REQUEST").doesNotContainKey("path");
        assertThat(hm.getDetail()).isEqualTo("Invalid request");
    }

    @Test
    void streamAbortedRethrownWithoutProblemOrSecondLog() {
        // 响应尚未提交：仍原样重抛，交给容器（返回 500 / 断开连接），不写 problem+json，处理器不再记 ERROR
        assertThatThrownBy(() -> mvc.perform(get("/demo/aborted")))
                .hasRootCauseInstanceOf(DemoAbortedException.class);
        assertThat(handlerLogs.list).noneMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR);
    }

    @Test
    void realStreamAbortExceptionsCarryMarker() throws Exception {
        for (String name : new String[] {"dev.conduit.server.export.ExportSupport$ExportAbortedException",
                "dev.conduit.server.ota.OtaDownloadController$DownloadAbortedException"}) {
            assertThat(StreamAbortedException.class.isAssignableFrom(Class.forName(name))).as(name).isTrue();
        }
    }

    @Test
    void unexpectedExceptionLoggedOnce() throws Exception {
        zh(get("/demo/boom")).andExpect(status().isInternalServerError());
        assertThat(handlerLogs.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR).hasSize(1);
    }

    @Test
    void securityExceptionsRethrown() {
        assertThatThrownBy(() -> mvc.perform(get("/demo/denied")))
                .hasRootCauseInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> mvc.perform(get("/demo/unauth")))
                .hasRootCauseInstanceOf(BadCredentialsException.class);
    }

    @Test
    void recodeKeepsKeyAndArgs() {
        ApiException source = ApiException.badRequest("DEMO_CODE", "withArgs", "a", 1);
        ApiException recoded = ApiException.recode(source, HttpStatus.CONFLICT, "OTHER_CODE");
        assertThat(recoded.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(recoded.code()).isEqualTo("OTHER_CODE");
        assertThat(recoded.messageKey()).isEqualTo("error.DEMO_CODE.withArgs");
        assertThat(recoded.args()).containsExactly("a", 1);
    }

    @Test
    void getMessageIsCodeKeyAndArgs() {
        ApiException e = ApiException.notFound("DEMO_CODE", "withArgs", "a", 2);
        assertThat(e.getMessage()).contains("DEMO_CODE").contains("error.DEMO_CODE.withArgs").contains("a");
        assertThat(ApiException.conflict("DEMO_CODE").messageKey()).isEqualTo("error.DEMO_CODE");
        assertThat(ApiException.of(HttpStatus.CONFLICT, "DEMO_CODE", null).messageKey()).isEqualTo("error.DEMO_CODE");
        assertThat(ApiException.forbidden("FORBIDDEN").status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ApiException.unauthorized("UNAUTHENTICATED").status()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(ApiException.unavailable("SERVICE_UNAVAILABLE").status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void reservedKeysAreRejected() {
        ApiException e = ApiException.badRequest("INVALID_FILTER");
        for (String k : new String[] {"type", "title", "status", "detail", "instance", "code"}) {
            assertThatThrownBy(() -> e.with(k, 1)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void defaultCodes() {
        assertThat(ErrorMessages.defaultCode(HttpStatus.BAD_REQUEST)).isEqualTo("BAD_REQUEST");
        assertThat(ErrorMessages.defaultCode(HttpStatus.UNAUTHORIZED)).isEqualTo("UNAUTHENTICATED");
        assertThat(ErrorMessages.defaultCode(HttpStatus.TOO_MANY_REQUESTS)).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(ErrorMessages.defaultCode(HttpStatus.PAYLOAD_TOO_LARGE)).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(ErrorMessages.defaultCode(HttpStatus.I_AM_A_TEAPOT)).isEqualTo("HTTP_418");
        ErrorMessages messages = TestErrorMessages.create();
        assertThat(messages.problem(HttpStatus.I_AM_A_TEAPOT, "HTTP_418", null, null, Locale.ENGLISH).getDetail())
                .isEqualTo("Request failed (418)");
    }

    /** 测试控制器：按路径抛出各类异常。 */
    @RestController
    static class DemoController {

        @GetMapping("/demo/api")
        void api() {
            throw ApiException.conflict("DEMO_CODE");
        }

        @GetMapping("/demo/variant")
        void variant() {
            throw ApiException.badRequest("DEMO_CODE", "withArgs", "it's", 10000);
        }

        @GetMapping("/demo/missing")
        void missing() {
            throw ApiException.notFound("NO_SUCH_CODE");
        }

        @GetMapping("/demo/props")
        void props() {
            throw ApiException.conflict("DEMO_CODE").with("version", 3);
        }

        @GetMapping("/demo/integrity")
        void integrity() {
            throw new DataIntegrityViolationException("fk violated");
        }

        @GetMapping("/demo/duplicate")
        void duplicate() {
            throw new DuplicateKeyException("dup");
        }

        @GetMapping("/demo/multipart")
        void multipart() {
            throw new MaxUploadSizeExceededException(2 * 1024 * 1024);
        }

        @PostMapping("/demo/user")
        void user(@Valid @RequestBody UserBody body) {
        }

        @PostMapping("/demo/login")
        void login(@Valid @RequestBody dev.conduit.server.auth.AuthDtos.LoginRequest body) {
        }

        @PostMapping("/demo/product")
        void product(@Valid @RequestBody ProductDtos.SaveProductRequest body) {
        }

        @PostMapping("/demo/typed")
        void typed(@RequestBody TypedBody body) {
        }

        @GetMapping("/demo/param")
        void param(@RequestParam int page) {
        }

        @GetMapping("/demo/boom")
        void boom() {
            throw new IllegalStateException("secret sql text");
        }

        @GetMapping("/demo/aborted")
        void aborted() {
            throw new DemoAbortedException();
        }

        @GetMapping("/demo/denied")
        void denied() {
            throw new AccessDeniedException("denied");
        }

        @GetMapping("/demo/unauth")
        void unauth() {
            throw new BadCredentialsException("bad");
        }
    }

    /** 带 @Validated 的控制器（经 AOP 代理做方法校验）。 */
    @RestController
    @Validated
    static class ValidatedController {

        @GetMapping("/validated/page")
        public void page(@RequestParam @Min(value = 1, message = "{validation.min1}") int page) {
        }
    }

    /** 不带 @Validated 的控制器：由 Spring MVC 内建的方法校验处理参数约束。 */
    @RestController
    static class BuiltInValidationController {

        @GetMapping("/builtin/size")
        public void size(@RequestParam @Max(value = 100, message = "{validation.max100}") int size) {
        }
    }

    /** 模拟导出 / 下载中途放弃的异常（带标记接口）。 */
    static class DemoAbortedException extends RuntimeException implements StreamAbortedException {
        DemoAbortedException() {
            super("aborted");
        }
    }

    record UserBody(@NotBlank(message = "{validation.notBlank}") String username) {
    }

    record TypedBody(Integer count, Inner inner) {
    }

    record Inner(Integer count) {
    }
}
