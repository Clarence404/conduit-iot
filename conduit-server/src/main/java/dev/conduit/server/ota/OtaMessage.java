package dev.conduit.server.ota;

/**
 * 设备经 {@code up/ota} 上报的 OTA 报文（V0.4-C spec 4.2），由 {@link OtaMessageParser} 解析得出：版本上报 {@link Inform}
 * 或进度上报 {@link Progress}。
 */
public sealed interface OtaMessage permits OtaMessage.Inform, OtaMessage.Progress {

    /**
     * 版本上报 {@code {"method":"inform","version"}}：设备每次连上后、升级重启后发送。平台以它的版本等于目标版本判升级成功。
     *
     * @param version 设备当前固件版本（已按 {@link OtaVersions#valid} 校验）
     */
    record Inform(String version) implements OtaMessage {
    }

    /**
     * 进度上报 {@code {"method":"progress","id","step","percent","code","message"}}。
     *
     * @param id      升级 id（1～64 字符）
     * @param step    DOWNLOADING / VERIFYING / INSTALLING / FAILED
     * @param percent 0～100，可为 null（未提供）
     * @param code    结果码；step 为 FAILED 时必为非 0，其他步骤可为 null
     * @param message 说明（≤ 256 字符），可为 null
     */
    record Progress(String id, String step, Integer percent, Integer code, String message) implements OtaMessage {

        /** 是否是设备报失败（升级随之 FAILED）。 */
        public boolean failed() {
            return OtaUpgrade.STEP_FAILED.equals(step);
        }
    }
}
