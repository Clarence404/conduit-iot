package dev.conduit.server.device;

import dev.conduit.server.organization.OrganizationScopeResolver;
import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;

/**
 * 设备列表的排序（V0.6-A spec 4.2，仪表盘设备表取「按名称前 N 台」用）：缺省按 id 倒序（最新创建在前），
 * {@code name} 按设备名称升序、名称相同按 deviceKey 升序。数据库路径与 online / reported 的内存路径都沿用同一条 SQL 的顺序。
 */
public enum DeviceSort {
    /** 缺省：id 倒序 */
    ID_DESC,
    /** 名称升序，deviceKey 兜底 */
    NAME;

    /**
     * 解析请求参数 {@code sort}：空或空白为缺省，{@code name} 为按名称；其他值 400 {@code INVALID_FILTER}。
     */
    public static DeviceSort parse(String value) {
        if (value == null || value.isBlank()) {
            return ID_DESC;
        }
        if (value.equals("name")) {
            return NAME;
        }
        throw ApiException.legacy(HttpStatus.BAD_REQUEST, "sort 只能是 name", OrganizationScopeResolver.INVALID_FILTER);
    }
}
