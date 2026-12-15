package dev.conduit.server.rules.runtime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * 槽状态的存档编码（spec 6.3）。格式：1 字节格式版本（未压缩，当前为 1）+ Deflater 压缩的正文。
 * 处理器自己的状态字节由 {@link KeyedProcessor#encode} 产生。
 * 解码时处理器 id 未知的条目（状态与定时器）被丢弃并计入 {@link SlotState#droppedOnDecode()}，
 * 并把槽标记为 dirty，使下次存档把丢弃固化。
 */
public final class SlotStateCodec {

    /** 当前存档格式版本。 */
    public static final int FORMAT_VERSION = 1;

    private SlotStateCodec() {
    }

    /** 编码；不修改 state。设备与实例按键排序写出，字节与插入历史无关。 */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static byte[] encode(SlotState state, ProcessorRegistry registry) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write(FORMAT_VERSION);
        Deflater deflater = new Deflater();
        try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(bos, deflater))) {
            out.writeBoolean(state.appliedId() != null);
            if (state.appliedId() != null) {
                out.writeUTF(state.appliedId());
            }
            out.writeInt(state.devices().size());
            for (var de : new java.util.TreeMap<>(state.devices()).entrySet()) {
                out.writeUTF(de.getKey());
                out.writeLong(de.getValue().maxTs);
                out.writeInt(de.getValue().entries.size());
                for (var en : de.getValue().entries.entrySet().stream()
                        .sorted(java.util.Map.Entry.comparingByKey(java.util.Comparator
                                .comparing(SlotState.InstanceKey::processorId)
                                .thenComparing(SlotState.InstanceKey::instanceKey)))
                        .toList()) {
                    String pid = en.getKey().processorId();
                    KeyedProcessor p = registry.get(pid);
                    if (p == null) {
                        throw new IllegalStateException("编码时处理器未注册：" + pid);
                    }
                    byte[] bytes = p.encode(en.getValue().state());
                    out.writeUTF(pid);
                    out.writeUTF(en.getKey().instanceKey());
                    out.writeLong(en.getValue().configVersion());
                    out.writeInt(bytes.length);
                    out.write(bytes);
                }
            }
            var timers = state.timers();
            out.writeInt(timers.size());
            for (DeviceTimer t : timers) {
                out.writeUTF(t.deviceKey());
                out.writeUTF(t.processorId());
                out.writeUTF(t.instanceKey());
                out.writeLong(t.fireAt());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            deflater.end();
        }
        return bos.toByteArray();
    }

    /**
     * 解码。
     *
     * @throws IllegalArgumentException 格式版本不受支持或数据损坏
     */
    public static SlotState decode(int slot, byte[] data, ProcessorRegistry registry) {
        if (data == null || data.length < 1 || data[0] != FORMAT_VERSION) {
            throw new IllegalArgumentException("不支持的槽存档格式版本：" + (data == null || data.length < 1 ? "空" : data[0]));
        }
        SlotState s = new SlotState(slot);
        int dropped = 0;
        Inflater inflater = new Inflater();
        byte[] body;
        try (InflaterInputStream inflated = new InflaterInputStream(
                new ByteArrayInputStream(data, 1, data.length - 1), inflater)) {
            // 先完整解压：长度 / 计数字段要与「剩余字节数」比较，才能在不分配大数组的前提下拒绝损坏的存档
            body = inflated.readAllBytes();
        } catch (IOException e) {
            inflater.end();
            throw new IllegalArgumentException("槽存档损坏", e);
        }
        inflater.end();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readBoolean()) {
                s.appliedId(in.readUTF());
            }
            int devices = checkedCount(in);
            for (int i = 0; i < devices; i++) {
                String dk = in.readUTF();
                long maxTs = in.readLong();
                SlotState.DeviceData d = s.device(dk);
                d.maxTs = maxTs;
                int n = checkedCount(in);
                for (int j = 0; j < n; j++) {
                    String pid = in.readUTF();
                    String ik = in.readUTF();
                    long cv = in.readLong();
                    byte[] bytes = new byte[checkedCount(in)];
                    in.readFully(bytes);
                    KeyedProcessor<?> p = registry.get(pid);
                    if (p == null) {
                        dropped++;
                        continue;
                    }
                    d.entries.put(new SlotState.InstanceKey(pid, ik), new SlotState.Entry(p.decode(bytes), cv));
                }
            }
            int timers = checkedCount(in);
            for (int i = 0; i < timers; i++) {
                DeviceTimer t = new DeviceTimer(in.readUTF(), in.readUTF(), in.readUTF(), in.readLong());
                if (registry.get(t.processorId()) == null) {
                    dropped++;
                } else {
                    s.scheduleTimer(t);
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("槽存档损坏", e);
        }
        s.droppedOnDecode(dropped);
        if (dropped > 0) {
            s.markDirty();
        }
        return s;
    }

    /**
     * 读出一个长度 / 计数字段并校验 0 ≤ n ≤ 剩余字节数（每个元素至少占 1 字节），否则视为损坏存档。
     * 防止损坏或恶意的长度字段触发巨大的数组分配或超长循环。
     */
    private static int checkedCount(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > in.available()) {
            throw new IllegalArgumentException("槽存档损坏：长度字段 " + n + " 超过剩余字节数 " + in.available());
        }
        return n;
    }
}
