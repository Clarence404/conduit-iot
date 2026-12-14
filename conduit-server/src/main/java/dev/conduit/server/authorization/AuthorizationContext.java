package dev.conduit.server.authorization;

/** 请求范围在 finally 清理；后台接入/重放只按可信设备身份和租户处理，不复用用户范围。 */
public final class AuthorizationContext {
    /** 本次请求实际使用的权限码及范围，供 SQL 拦截器共享。 */
    public record State(AuthorizedScope scope, String permission) { }
    private static final ThreadLocal<State> CURRENT = new ThreadLocal<>();
    public static State current() { return CURRENT.get(); }
    public static void set(AuthorizedScope scope,String permission) { CURRENT.set(new State(scope,permission)); }
    public static void clear() { CURRENT.remove(); }
    /**
     * 在不带授权范围的状态下执行查询，结束后恢复原状态（租户过滤不受影响）。
     * 只给「数值本身属于某个资源、不应随调用者可见范围变化」的计数类查询使用，例如网关的子设备数上限：
     * 受限账号按自己看到的子设备计数会绕过上限。查询结果不得把范围外资源的内容带回给调用者。
     */
    public static <T> T unscoped(java.util.function.Supplier<T> query) {
        State saved=CURRENT.get();
        CURRENT.remove();
        try { return query.get(); }
        finally { if(saved!=null) CURRENT.set(saved); }
    }
    /**
     * 当前请求在给定项目 / 站点上实际持有的权限码（租户级绑定 + 该项目绑定 + 该站点绑定；只读模式只留 {@code .read}）。
     * 未设置请求范围（shadow 授权模式或后台线程）时返回 null。
     * <p><b>不只是界面提示</b>：也用于授权判定——{@code ShadowService.canReadLatest} 据此决定影子视图是否带上报值与同步状态。
     * 因此必须与授权绑定的项目 / 站点范围严格一致（与 SQL 范围拦截器同一套 grants），改动时同步检查这些调用方。
     * 列表、详情与写入仍必须经过 SQL 范围校验，不能只靠它放行。
     */
    public static java.util.Set<String> permissions(Long project, Long site) {
        State state=current();
        if(state==null) return null;
        return state.scope().grants().stream().filter(g->g.scope().equals("TENANT")
                || (project!=null && g.scope().equals("PROJECT") && project.equals(g.project()))
                || (site!=null && g.scope().equals("SITE") && site.equals(g.site())))
                .flatMap(g->g.permissions().stream()).filter(p->state.scope().writable() || p.endsWith(".read"))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
    private AuthorizationContext() { }
}
