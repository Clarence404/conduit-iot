package dev.conduit.server.transfer;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.web.LocalizedMessage;

import java.util.List;
import java.util.Map;

/** 配置导入的请求与结果（V0.7-C）。 */
public final class ConfigTransferDtos {

    private ConfigTransferDtos() {
    }

    /** 已存在的配置怎么办：KEEP 保留现有的（缺省），OVERWRITE 用文件覆盖。 */
    public enum Mode { KEEP, OVERWRITE }

    /** 一项的处理结果。 */
    public enum Action { CREATE, UPDATE, UNCHANGED, SKIP, PROBLEM }

    /**
     * 预览与导入的请求。
     *
     * @param file        导出文件的内容
     * @param mode        缺省 KEEP
     * @param enableRules 新建的告警规则沿用来源的启停状态；缺省 false = 一律停用
     * @param digest      导入时必填：预览返回的摘要，结果与预览不同时 409
     */
    public record ImportRequest(JsonNode file, String mode, Boolean enableRules, String digest) {
    }

    /**
     * 一条问题。
     *
     * @param field 出错的位置（如属性标识），可空
     */
    public record Problem(String field, LocalizedMessage message) {
    }

    /**
     * 一项配置的结果。
     *
     * @param type     CUSTOMER / PROJECT / SITE / ASSET / ROLE / PRODUCT / ALARM_RULE / DASHBOARD / REPORT_SCHEDULE
     * @param key      编码、产品 Key 或角色键；只有名称的为 null
     * @param code     有问题时的错误码
     * @param problems 有问题时的原因
     * @param notes    需要留意的事（如产品 Key 会变）
     */
    public record Item(String type, String key, String name, Action action, String code, List<Problem> problems,
                       List<LocalizedMessage> notes) {
    }

    /**
     * 预览或导入的结果。
     *
     * @param applied 是否已生效（预览为 false）
     * @param digest  结果摘要，导入时原样带回
     * @param counts  各处理结果的项数
     */
    public record ImportResult(boolean applied, String digest, String sourceTenant, String exportedAt,
                               Map<Action, Integer> counts, List<Item> items) {
    }
}
