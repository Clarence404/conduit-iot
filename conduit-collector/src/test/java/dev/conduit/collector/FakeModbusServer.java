package dev.conduit.collector;

import dev.conduit.collector.config.CollectorConfig.Framing;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** 测试用的 Modbus 设备：保持寄存器与线圈可随时改写；可以让某个站号不回应、某些地址不存在。 */
final class FakeModbusServer implements AutoCloseable {

    final Map<Integer, Integer> registers = new ConcurrentHashMap<>();
    final Set<Integer> missing = ConcurrentHashMap.newKeySet();
    final Set<Integer> silentUnits = ConcurrentHashMap.newKeySet();
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger connections = new AtomicInteger();
    private final Framing framing;
    private final ServerSocket server;

    FakeModbusServer(Framing framing) throws IOException {
        this.framing = framing;
        this.server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    connections.incrementAndGet();
                    Thread.ofVirtual().start(() -> serve(s));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    int port() {
        return server.getLocalPort();
    }

    private void serve(Socket s) {
        try (s; DataInputStream in = new DataInputStream(s.getInputStream()); OutputStream out = s.getOutputStream()) {
            while (true) {
                byte[] head = in.readNBytes(framing == Framing.TCP ? 7 : 1);
                if (head.length == 0) {
                    return;
                }
                byte[] pdu = in.readNBytes(5);
                if (framing != Framing.TCP) {
                    in.readNBytes(2);
                }
                requests.incrementAndGet();
                int unit = head[head.length - 1] & 0xFF;
                if (silentUnits.contains(unit)) {
                    continue;
                }
                byte[] reply = reply(pdu);
                byte[] frame;
                if (framing == Framing.TCP) {
                    frame = new byte[7 + reply.length];
                    System.arraycopy(head, 0, frame, 0, 7);
                    frame[5] = (byte) (reply.length + 1);
                    System.arraycopy(reply, 0, frame, 7, reply.length);
                } else {
                    frame = new byte[3 + reply.length];
                    frame[0] = head[0];
                    System.arraycopy(reply, 0, frame, 1, reply.length);
                    int crc = crc(frame, frame.length - 2);
                    frame[frame.length - 2] = (byte) crc;
                    frame[frame.length - 1] = (byte) (crc >> 8);
                }
                out.write(frame);
            }
        } catch (IOException ignored) {
            // 对方断开
        }
    }

    private byte[] reply(byte[] pdu) {
        int address = (pdu[1] & 0xFF) << 8 | pdu[2] & 0xFF;
        int count = (pdu[3] & 0xFF) << 8 | pdu[4] & 0xFF;
        for (int i = 0; i < count; i++) {
            if (missing.contains(address + i)) {
                return new byte[]{(byte) (pdu[0] | 0x80), 2};
            }
        }
        if (pdu[0] <= 2) {
            byte[] r = new byte[2 + (count + 7) / 8];
            r[0] = pdu[0];
            r[1] = (byte) (r.length - 2);
            for (int i = 0; i < count; i++) {
                r[2 + i / 8] |= (byte) (registers.getOrDefault(address + i, 0) << i % 8);
            }
            return r;
        }
        byte[] r = new byte[2 + count * 2];
        r[0] = pdu[0];
        r[1] = (byte) (count * 2);
        for (int i = 0; i < count; i++) {
            int v = registers.getOrDefault(address + i, 0);
            r[2 + i * 2] = (byte) (v >> 8);
            r[3 + i * 2] = (byte) v;
        }
        return r;
    }

    private static int crc(byte[] b, int length) {
        int crc = 0xFFFF;
        for (int i = 0; i < length; i++) {
            crc ^= b[i] & 0xFF;
            for (int k = 0; k < 8; k++) {
                crc = (crc & 1) != 0 ? crc >> 1 ^ 0xA001 : crc >> 1;
            }
        }
        return crc;
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
