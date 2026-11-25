package dev.conduit.server.thingmodel;

import dev.conduit.server.thingmodel.ThingModelDtos.ServiceParamRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceRequest;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 服务定义校验与实体转换（新增、修改共用）。参数的类型与约束检查复用 {@link PropertyRules}。 */
final class ServiceRules {

    static final int MAX_PARAMS = 16;
    static final int MIN_TIMEOUT = 5;
    static final int MAX_TIMEOUT = 60;
    static final int DEFAULT_TIMEOUT = 10;

    private ServiceRules() {
    }

    /** 返回全部错误，为空表示合法。 */
    static List<String> check(ServiceRequest r) {
        List<String> errors = new ArrayList<>();
        String id = r.identifier();
        if (id == null || !PropertyRules.IDENTIFIER.matcher(id).matches()) {
            errors.add("标识须以字母开头，只含字母、数字、下划线，最长 64 个字符");
        }
        if (r.name() == null || r.name().isBlank()) {
            errors.add("名称不能为空");
        } else if (r.name().length() > PropertyRules.MAX_NAME) {
            errors.add("名称最长 64 个字符");
        }
        if (r.description() != null && r.description().length() > PropertyRules.MAX_DESCRIPTION) {
            errors.add("说明最长 256 个字符");
        }
        if (r.timeoutSeconds() != null && (r.timeoutSeconds() < MIN_TIMEOUT || r.timeoutSeconds() > MAX_TIMEOUT)) {
            errors.add("超时时间须在 5～60 秒之间");
        }
        List<ServiceParamRequest> params = r.inputParams() == null ? List.of() : r.inputParams();
        if (params.size() > MAX_PARAMS) {
            errors.add("输入参数最多 16 个");
        }
        Set<String> seen = new HashSet<>();
        for (ServiceParamRequest p : params) {
            if (p == null) {
                errors.add("输入参数不能为空");
                continue;
            }
            if (p.identifier() != null && !seen.add(p.identifier())) {
                errors.add("参数标识重复：" + p.identifier());
            }
            for (String e : checkParam(p)) {
                errors.add("参数 " + p.identifier() + "：" + e);
            }
        }
        return errors;
    }

    /** 校验单个输入参数：标识、名称、类型、单位，其余约束与属性相同；整数参数不允许设置小数位。 */
    private static List<String> checkParam(ServiceParamRequest p) {
        List<String> errors = new ArrayList<>();
        if (p.identifier() == null || !PropertyRules.IDENTIFIER.matcher(p.identifier()).matches()) {
            errors.add("标识须以字母开头，只含字母、数字、下划线，最长 64 个字符");
        }
        if (p.name() == null || p.name().isBlank()) {
            errors.add("名称不能为空");
        } else if (p.name().length() > PropertyRules.MAX_NAME) {
            errors.add("名称最长 64 个字符");
        }
        DataType type = PropertyRules.parseType(p.dataType());
        if (type == null) {
            errors.add("数据类型必须是 DOUBLE、INT、BOOL、TEXT、ENUM 之一");
        }
        if (p.unit() != null && p.unit().length() > PropertyRules.MAX_UNIT) {
            errors.add("单位最长 16 个字符");
        }
        if (type == DataType.INT && p.decimals() != null) {
            errors.add("整数类型不能设置小数位数");
        }
        errors.addAll(PropertyRules.checkConstraints(type, p.min(), p.max(), p.decimals(), p.enumItems()));
        return errors;
    }

    /** 超时秒数缺省取 10。 */
    static int effectiveTimeout(Integer requested) {
        return requested == null ? DEFAULT_TIMEOUT : requested;
    }

    /** 把合法请求写入实体（调用前 check 必须为空）。identifier 由调用方处理。 */
    static void apply(ServiceRequest r, ServiceDefinition target) {
        target.setName(r.name().trim());
        target.setDescription(r.description() == null || r.description().isBlank() ? null : r.description().trim());
        target.setTimeoutSeconds(effectiveTimeout(r.timeoutSeconds()));
        List<ServiceParamRequest> params = r.inputParams() == null ? List.of() : r.inputParams();
        target.setInputParams(params.stream().map(ServiceRules::toParam).toList());
    }

    /** 请求参数转存储形态；非枚举类型丢弃枚举项，required 缺省为 true。 */
    private static ServiceParam toParam(ServiceParamRequest p) {
        DataType type = PropertyRules.parseType(p.dataType());
        List<EnumItem> items = type == DataType.ENUM
                ? p.enumItems().stream()
                        .map(i -> new EnumItem(PropertyRules.integerValue(i.value()), i.label().trim())).toList()
                : null;
        String unit = p.unit() == null || p.unit().isBlank() ? null : p.unit().trim();
        return new ServiceParam(p.identifier(), p.name().trim(), type, !Boolean.FALSE.equals(p.required()),
                p.min(), p.max(), p.decimals(), items, unit);
    }
}
