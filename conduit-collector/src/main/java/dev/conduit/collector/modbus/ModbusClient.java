package dev.conduit.collector.modbus;

import dev.conduit.collector.config.CollectorConfig.Framing;
import dev.conduit.collector.config.Point.Area;
import dev.conduit.collector.poll.Connection;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 只读的 Modbus 客户端（V1.1-B）：一条连接、一问一答。支持 Modbus TCP 与串口服务器透传的 RTU。
 * 任何读写错误或对不上的应答都关掉连接、下次重连：RTU 没有事务号，留着旧连接会把迟到的应答当成下一次的结果。
 * 不是线程安全的，同一地址由一个线程使用。
 */
public final class ModbusClient implements Connection {

    /** 一次最多读的寄存器数与位数（协议规定）。 */
    public static final int MAX_REGISTERS = 125;
    public static final int MAX_BITS = 2000;

    private final String host;
    private final int port;
    private final Framing framing;
    private final int timeoutMillis;
    private Socket socket;
    private DataInputStream in;
    private int transaction;

    public ModbusClient(String host, int port, Framing framing, int timeoutMillis) {
        this.host = host;
        this.port = port;
        this.framing = framing;
        this.timeoutMillis = timeoutMillis;
    }

    /**
     * 读一段连续地址。
     *
     * @param count 寄存器数，或位数
     * @return 应答的数据字节：寄存器每个 2 字节、高字节在前；位按 8 个一组、低位在前
     * @throws ModbusException 设备回了异常码
     * @throws IOException     连不上、超时或应答不对
     */
    public byte[] read(int unitId, Area area, int address, int count) throws IOException {
        int expected = area.bits() ? (count + 7) / 8 : count * 2;
        try {
            connect();
            byte[] pdu = {(byte) area.function(), (byte) (address >> 8), (byte) address, (byte) (count >> 8), (byte) count};
            return framing == Framing.TCP ? tcp(unitId, pdu, expected) : rtu(unitId, pdu, expected);
        } catch (ModbusException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    private void connect() throws IOException {
        if (socket != null) {
            return;
        }
        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(timeoutMillis);
            s.connect(new InetSocketAddress(host, port), timeoutMillis);
            in = new DataInputStream(s.getInputStream());
            socket = s;
        } finally {
            if (socket == null) {
                s.close();
            }
        }
    }

    private byte[] tcp(int unitId, byte[] pdu, int expected) throws IOException {
        transaction = (transaction + 1) & 0xFFFF;
        byte[] frame = new byte[7 + pdu.length];
        frame[0] = (byte) (transaction >> 8);
        frame[1] = (byte) transaction;
        frame[5] = (byte) (pdu.length + 1);
        frame[6] = (byte) unitId;
        System.arraycopy(pdu, 0, frame, 7, pdu.length);
        socket.getOutputStream().write(frame);
        int id = in.readUnsignedShort();
        int protocol = in.readUnsignedShort();
        int length = in.readUnsignedShort();
        if (id != transaction || protocol != 0 || length < 3 || length > 254) {
            throw new IOException("Unexpected Modbus TCP reply");
        }
        byte[] body = new byte[length];
        in.readFully(body);
        return data(body, 1, length - 1, unitId, pdu[0], expected);
    }

    private byte[] rtu(int unitId, byte[] pdu, int expected) throws IOException {
        byte[] frame = new byte[pdu.length + 3];
        frame[0] = (byte) unitId;
        System.arraycopy(pdu, 0, frame, 1, pdu.length);
        int crc = crc(frame, frame.length - 2);
        frame[frame.length - 2] = (byte) crc;
        frame[frame.length - 1] = (byte) (crc >> 8);
        socket.getOutputStream().write(frame);
        byte[] head = new byte[3];
        in.readFully(head);
        // 异常应答：站号、功能码 + 0x80、异常码、CRC；正常应答第三个字节是数据长度
        int rest = (head[1] & 0x80) != 0 ? 2 : (head[2] & 0xFF) + 2;
        byte[] body = new byte[3 + rest];
        System.arraycopy(head, 0, body, 0, 3);
        in.readFully(body, 3, rest);
        int got = (body[body.length - 2] & 0xFF) | (body[body.length - 1] & 0xFF) << 8;
        if (got != crc(body, body.length - 2)) {
            throw new IOException("Modbus RTU checksum mismatch");
        }
        return data(body, 1, body.length - 3, unitId, pdu[0], expected);
    }

    /** 检查站号与功能码，取出数据。{@code from} 起为功能码，共 {@code length} 字节。 */
    private static byte[] data(byte[] body, int from, int length, int unitId, byte function, int expected)
            throws IOException {
        if ((body[0] & 0xFF) != unitId) {
            throw new IOException("Reply from another unit " + (body[0] & 0xFF));
        }
        if (body[from] == (byte) (function | 0x80)) {
            throw new ModbusException(body[from + 1] & 0xFF);
        }
        if (body[from] != function || (body[from + 1] & 0xFF) != expected || length != expected + 2) {
            throw new IOException("Unexpected Modbus reply");
        }
        byte[] data = new byte[expected];
        System.arraycopy(body, from + 2, data, 0, expected);
        return data;
    }

    /** Modbus RTU 的 CRC-16。 */
    static int crc(byte[] bytes, int length) {
        int crc = 0xFFFF;
        for (int i = 0; i < length; i++) {
            crc ^= bytes[i] & 0xFF;
            for (int b = 0; b < 8; b++) {
                crc = (crc & 1) != 0 ? (crc >> 1) ^ 0xA001 : crc >> 1;
            }
        }
        return crc;
    }

    @Override
    public void close() {
        Socket s = socket;
        socket = null;
        in = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 本来就要丢掉这条连接
            }
        }
    }
}
