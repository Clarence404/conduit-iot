package dev.conduit.collector.modbus;

import java.io.IOException;

/** 设备用异常码拒绝了读取（连接仍然可用），与连不上、超时区分开。 */
public class ModbusException extends IOException {

    private final int code;

    public ModbusException(int code) {
        super("Modbus exception " + code);
        this.code = code;
    }

    /** 异常码：1 不支持的功能，2 地址不存在，3 数量不对，4 设备故障，6 忙，10 / 11 网关后面的设备没有回应。 */
    public int code() {
        return code;
    }
}
