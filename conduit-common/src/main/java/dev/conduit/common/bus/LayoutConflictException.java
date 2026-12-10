package dev.conduit.common.bus;

/**
 * 总线布局切换被拒绝：当前状态不允许（切换进行中、流条数不是当前的 2 倍等）。
 * {@link #code()} 为稳定的错误码，供 REST 层映射为 HTTP 状态与错误码。
 */
public class LayoutConflictException extends RuntimeException {

    private final String code;

    /**
     * @param code 错误码，如 {@code LAYOUT_SWITCH_IN_PROGRESS}、{@code INVALID_STREAM_COUNT}
     */
    public LayoutConflictException(String code) {
        super(code);
        this.code = code;
    }

    /** 稳定的错误码。 */
    public String code() {
        return code;
    }
}
