package dev.conduit.simulator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * 模拟的 Modbus TCP 电表（V1.1-B），按站号区分：保持寄存器 0 / 2 / 4 为三相电压（32 位浮点，低位寄存器在前），
 * 12 为有功功率（16 位，单位 0.1 kW），线圈 3 为开关状态。2 号没有线圈，用来演示「1 个测点读不了」；
 * 3 号每 20 分钟有 5 分钟不回应，用来演示离线。只监听本机。
 */
final class ModbusMeters {

    private static final Logger log = LoggerFactory.getLogger(ModbusMeters.class);
    private final ServerSocket server;

    ModbusMeters(int port) throws IOException {
        this.server = new ServerSocket(port, 10, InetAddress.getLoopbackAddress());
    }

    int port() {
        return server.getLocalPort();
    }

    void start() {
        Thread.ofVirtual().name("modbus-meters").start(() -> {
            while (true) {
                try {
                    Socket s = server.accept();
                    Thread.ofVirtual().start(() -> serve(s));
                } catch (IOException e) {
                    log.warn("Simulated Modbus meters stopped: {}", e.toString());
                    return;
                }
            }
        });
    }

    private static void serve(Socket socket) {
        try (socket; DataInputStream in = new DataInputStream(socket.getInputStream());
             OutputStream out = socket.getOutputStream()) {
            while (true) {
                byte[] head = in.readNBytes(7);
                if (head.length < 7) {
                    return;
                }
                byte[] pdu = in.readNBytes(5);
                int unit = head[6] & 0xFF;
                long now = System.currentTimeMillis();
                if (silent(unit, now)) {
                    continue;
                }
                byte[] reply = reply(unit, pdu, now);
                byte[] frame = new byte[7 + reply.length];
                System.arraycopy(head, 0, frame, 0, 7);
                frame[4] = 0;
                frame[5] = (byte) (reply.length + 1);
                System.arraycopy(reply, 0, frame, 7, reply.length);
                out.write(frame);
            }
        } catch (IOException e) {
            log.debug("Modbus connection closed: {}", e.toString());
        }
    }

    /** 3 号电表此刻是否装作断电。 */
    static boolean silent(int unit, long now) {
        return unit == 3 && Math.floorMod(now, 20 * 60_000L) >= 15 * 60_000L;
    }

    /** 应答一次读取；不支持的功能回异常码 1，不存在的地址回 2。 */
    static byte[] reply(int unit, byte[] pdu, long now) {
        int function = pdu[0];
        int address = (pdu[1] & 0xFF) << 8 | pdu[2] & 0xFF;
        int count = (pdu[3] & 0xFF) << 8 | pdu[4] & 0xFF;
        if (function == 1 && unit != 2 && address + count <= 8) {
            int bits = 0;
            for (int i = 0; i < count; i++) {
                bits |= (address + i == 3 && now / 300_000 % 4 != unit % 4 ? 1 : 0) << i;
            }
            return new byte[]{1, 1, (byte) bits};
        }
        if (function == 3 && address + count <= 20) {
            byte[] r = new byte[2 + count * 2];
            r[0] = 3;
            r[1] = (byte) (count * 2);
            for (int i = 0; i < count; i++) {
                int v = register(unit, address + i, now);
                r[2 + i * 2] = (byte) (v >> 8);
                r[3 + i * 2] = (byte) v;
            }
            return r;
        }
        return new byte[]{(byte) (function | 0x80), (byte) (function == 1 || function == 3 ? 2 : 1)};
    }

    private static int register(int unit, int address, long now) {
        double wave = Math.sin(now / 600_000.0 + unit);
        if (address < 6) {
            int phase = address / 2;
            int bits = Float.floatToIntBits((float) (Math.round((220 + 3 * wave + phase * 0.7) * 10) / 10.0));
            return address % 2 == 0 ? bits & 0xFFFF : bits >>> 16;
        }
        return address == 12 ? (int) Math.round(10 * (18 + 6 * wave + unit)) : 0;
    }
}
