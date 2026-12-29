package dev.conduit.server.thingmodel;

import dev.conduit.server.thingmodel.ThingModelDtos.EnumItemRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.PropertyRequest;

import dev.conduit.server.web.LocalizedMessage;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 属性校验（新增、修改、导入共用，V0.2-A spec 5「属性校验」）。 */
final class PropertyRules {

    static final Pattern IDENTIFIER = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,63}$");
    /** 与 InfluxDB 3 表 property 的时间列、tag 列同名，写入必然被拒。 */
    static final Set<String> RESERVED_IDENTIFIERS = Set.of("time", "tenant_id", "product_key", "device_key");
    static final int MAX_PROPERTIES = 200;
    static final int MAX_ENUM_ITEMS = 64;
    static final int MAX_NAME = 64;
    static final int MAX_UNIT = 16;
    static final int MAX_DESCRIPTION = 256;

    /** 属性校验说明的目录键前缀。 */
    static final String MESSAGE_PREFIX = "message.thingModel.";

    private PropertyRules() {
    }

    /** 一条校验说明（{@code message.thingModel.<变体>}）。 */
    static LocalizedMessage message(String variant, Object... args) {
        return LocalizedMessage.of(MESSAGE_PREFIX + variant, args);
    }

    /**
     * 解析数据类型名称；null 或不是合法枚举名时返回 null（由 check 报校验错误），不抛异常。
     */
    static DataType parseType(String value) {
        if (value == null) {
            return null;
        }
        try {
            return DataType.valueOf(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 返回全部错误，为空表示合法。 */
    static List<LocalizedMessage> check(PropertyRequest r) {
        List<LocalizedMessage> errors = new ArrayList<>();
        String id = r.identifier();
        if (id == null || !IDENTIFIER.matcher(id).matches()) {
            errors.add(message("identifierFormat"));
        } else if (RESERVED_IDENTIFIERS.contains(id)) {
            errors.add(message("identifierReserved", id));
        }
        if (r.name() == null || r.name().isBlank()) {
            errors.add(message("nameRequired"));
        } else if (r.name().length() > MAX_NAME) {
            errors.add(message("nameTooLong"));
        }
        DataType type = parseType(r.dataType());
        if (type == null) {
            errors.add(message("dataType"));
        }
        if (r.unit() != null && r.unit().length() > MAX_UNIT) {
            errors.add(message("unitTooLong"));
        }
        if (r.description() != null && r.description().length() > MAX_DESCRIPTION) {
            errors.add(message("descriptionTooLong"));
        }
        if (r.expression() != null && Boolean.TRUE.equals(r.writable())) {
            errors.add(message("computedNotWritable"));
        }
        errors.addAll(checkConstraints(type, r.minValue(), r.maxValue(), r.decimals(), r.enumItems()));
        return errors;
    }

    /**
     * 校验数值约束与枚举项（属性与服务输入参数共用）：小数位 0～6；范围只允许数值类型、须有限且 min ≤ max；
     * 枚举类型须有合法枚举项，其他类型不得带枚举项。type 为 null（类型本身非法）时只检查与类型无关的部分。
     * 返回错误列表，为空表示合法。
     */
    static List<LocalizedMessage> checkConstraints(DataType type, Double min, Double max, Integer decimals,
                                         List<EnumItemRequest> enumItems) {
        List<LocalizedMessage> errors = new ArrayList<>();
        if (decimals != null && (decimals < 0 || decimals > 6)) {
            errors.add(message("decimalsRange"));
        }
        if ((min != null || max != null) && type != null && type != DataType.DOUBLE && type != DataType.INT) {
            errors.add(message("rangeNumericOnly"));
        }
        if ((min != null && !Double.isFinite(min)) || (max != null && !Double.isFinite(max))) {
            errors.add(message("rangeNotFinite"));
        } else if (min != null && max != null && min > max) {
            errors.add(message("rangeMinMax"));
        }
        List<EnumItemRequest> items = enumItems == null ? List.of() : enumItems;
        if (type == DataType.ENUM) {
            errors.addAll(checkEnumItems(items));
        } else if (type != null && !items.isEmpty()) {
            errors.add(message("enumNotAllowed"));
        }
        return errors;
    }

    /**
     * 校验枚举项：至少 1 个、至多 64 个，值必须是整数且不重复，名称非空。
     */
    private static List<LocalizedMessage> checkEnumItems(List<EnumItemRequest> items) {
        List<LocalizedMessage> errors = new ArrayList<>();
        if (items.isEmpty()) {
            errors.add(message("enumRequired"));
            return errors;
        }
        if (items.size() > MAX_ENUM_ITEMS) {
            errors.add(message("enumTooMany"));
        }
        Set<Long> seen = new HashSet<>();
        for (EnumItemRequest item : items) {
            if (item == null) {
                errors.add(message("enumItemNull"));
                continue;
            }
            Long value = integerValue(item.value());
            if (value == null) {
                errors.add(message("enumValueInteger", item.value()));
            } else if (!seen.add(value)) {
                errors.add(message("enumValueDuplicate", value));
            }
            if (item.label() == null || item.label().isBlank()) {
                errors.add(message("enumLabelRequired"));
            }
        }
        return errors;
    }

    /**
     * 把请求中的数值转为 long；只接受整数类型（Long/Integer/Short/Byte 以及不溢出的 BigInteger），
     * 小数（如 1.5）、溢出值和 null 返回 null。
     */
    static Long integerValue(Number n) {
        return switch (n) {
            case Long l -> l;
            case Integer i -> i.longValue();
            case Short s -> s.longValue();
            case Byte b -> b.longValue();
            case BigInteger b -> b.bitLength() < 64 ? b.longValue() : null;
            case null, default -> null;
        };
    }

    /** 把合法请求写入实体（调用前 check 必须为空）。identifier、dataType 由调用方处理。 */
    static void apply(PropertyRequest r, ProductProperty target) {
        target.setName(r.name().trim());
        target.setUnit(blankToNull(r.unit()));
        target.setMinValue(r.minValue());
        target.setMaxValue(r.maxValue());
        target.setDecimals(r.decimals());
        target.setEnumItems(parseType(r.dataType()) == DataType.ENUM
                ? r.enumItems().stream().map(i -> new EnumItem(integerValue(i.value()), i.label().trim())).toList()
                : null);
        target.setDescription(blankToNull(r.description()));
        if (r.expression() != null) {
            target.setExpression(r.expression().trim());
        }
        if (r.writable() != null) {
            target.setWritable(r.writable());
        } else if (target.getWritable() == null) {
            target.setWritable(false);
        }
    }

    /**
     * 空白串视为 null，否则去掉首尾空白。
     */
    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
