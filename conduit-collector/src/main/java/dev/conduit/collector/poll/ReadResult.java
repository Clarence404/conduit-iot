package dev.conduit.collector.poll;

import java.util.Map;

/**
 * 读一台设备的结果，与协议无关。
 *
 * @param values      读到的值；没有有效读数的测点不出现
 * @param pointErrors 读不了的测点与原因
 * @param error       整台设备读取失败的原因，成功为 null
 */
public record ReadResult(Map<String, Object> values, Map<String, ReadError> pointErrors, ReadError error) {

    /** 整台设备读不到。 */
    public static ReadResult failed(ReadError error) {
        return new ReadResult(Map.of(), Map.of(), error);
    }

    /** 按测点读完之后的结果：一个有效值都没有而又有测点出错时，当作整台读不到。 */
    public static ReadResult of(Map<String, Object> values, Map<String, ReadError> pointErrors) {
        return new ReadResult(values, pointErrors, values.isEmpty() && !pointErrors.isEmpty()
                ? pointErrors.values().iterator().next() : null);
    }
}
