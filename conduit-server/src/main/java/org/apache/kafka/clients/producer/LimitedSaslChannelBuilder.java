package org.apache.kafka.clients.producer;

import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.SaslAuthenticationException;
import org.apache.kafka.common.network.ChannelMetadataRegistry;
import org.apache.kafka.common.network.ConnectionMode;
import org.apache.kafka.common.network.InvalidReceiveException;
import org.apache.kafka.common.network.SaslChannelBuilder;
import org.apache.kafka.common.network.TransportLayer;
import org.apache.kafka.common.security.JaasContext;
import org.apache.kafka.common.security.auth.SecurityProtocol;
import org.apache.kafka.common.utils.LogContext;
import org.apache.kafka.common.utils.Time;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 需要登录的 Kafka 连接：登录阶段客户端按对方给的长度直接分配内存、按对方给的次数反复计算口令，两者都没有上限，
 * 因此在读到的字节上先检查。登录后的长度另由 Selector 限制，这里同样适用。
 */
final class LimitedSaslChannelBuilder extends SaslChannelBuilder {

    /** SCRAM 迭代次数上限；常见为 4096～60 万。 */
    static final int MAX_ITERATIONS = 1_000_000;
    /** 只在连接最初的这些应答里找 SCRAM 的迭代次数。 */
    private static final int LOGIN_FRAMES = 8;
    private static final Pattern SCRAM = Pattern.compile("r=[^,]+,s=[^,]+,i=([0-9]+)");

    private final SecurityProtocol protocol;
    private final int maxReceiveSize;

    LimitedSaslChannelBuilder(SecurityProtocol protocol, String mechanism, JaasContext jaas, LogContext log, int maxReceiveSize) {
        super(ConnectionMode.CLIENT, Map.of(mechanism, jaas), protocol, null, false, mechanism, true, null, null, null,
                Time.SYSTEM, log, null);
        this.protocol = protocol;
        this.maxReceiveSize = maxReceiveSize;
    }

    @Override
    protected TransportLayer buildTransportLayer(String id, SelectionKey key, SocketChannel socket,
                                                 ChannelMetadataRegistry registry) throws IOException {
        return new Limited(super.buildTransportLayer(id, key, socket, registry), maxReceiveSize);
    }

    @Override
    public String toString() {
        return "LimitedSaslChannelBuilder[" + protocol + "]";
    }

    /** 跟着「4 字节长度 + 内容」的分帧往下读，长度超限即断开；其余原样转交。 */
    static final class Limited implements TransportLayer {
        private final TransportLayer inner;
        private final int max;
        private int header;
        private int headerBytes;
        private int remaining;
        private int frames;
        private ByteArrayOutputStream login = new ByteArrayOutputStream();

        Limited(TransportLayer inner, int max) {
            this.inner = inner;
            this.max = max;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            int from = dst.position();
            int n = inner.read(dst);
            for (int i = from; i < from + n; i++) {
                accept(dst.get(i));
            }
            return n;
        }

        private void accept(byte b) {
            if (headerBytes < 4) {
                header = header << 8 | b & 0xff;
                if (++headerBytes == 4) {
                    if (header < 0 || header > max) {
                        throw new InvalidReceiveException("Invalid receive (size = " + header + " larger than " + max + ")");
                    }
                    remaining = header;
                    finishIfDone();
                }
                return;
            }
            if (login != null && login.size() < 8192) {
                login.write(b);
            }
            remaining--;
            finishIfDone();
        }

        private void finishIfDone() {
            if (remaining > 0) {
                return;
            }
            headerBytes = 0;
            header = 0;
            if (login != null) {
                Matcher m = SCRAM.matcher(login.toString(StandardCharsets.ISO_8859_1));
                if (m.find() && (m.group(1).length() > 9 || Integer.parseInt(m.group(1)) > MAX_ITERATIONS)) {
                    throw new SaslAuthenticationException("SCRAM iteration count too large");
                }
                login = ++frames < LOGIN_FRAMES ? new ByteArrayOutputStream() : null;
            }
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            long total = 0;
            for (int i = offset; i < offset + length; i++) {
                while (dsts[i].hasRemaining()) {
                    int n = read(dsts[i]);
                    if (n <= 0) {
                        return total > 0 ? total : n;
                    }
                    total += n;
                }
            }
            return total;
        }

        @Override
        public long read(ByteBuffer[] dsts) throws IOException {
            return read(dsts, 0, dsts.length);
        }

        @Override
        public boolean ready() {
            return inner.ready();
        }

        @Override
        public boolean finishConnect() throws IOException {
            return inner.finishConnect();
        }

        @Override
        public void disconnect() {
            inner.disconnect();
        }

        @Override
        public boolean isConnected() {
            return inner.isConnected();
        }

        @Override
        public SocketChannel socketChannel() {
            return inner.socketChannel();
        }

        @Override
        public SelectionKey selectionKey() {
            return inner.selectionKey();
        }

        @Override
        public void handshake() throws AuthenticationException, IOException {
            inner.handshake();
        }

        @Override
        public Principal peerPrincipal() throws IOException {
            return inner.peerPrincipal();
        }

        @Override
        public void addInterestOps(int ops) {
            inner.addInterestOps(ops);
        }

        @Override
        public void removeInterestOps(int ops) {
            inner.removeInterestOps(ops);
        }

        @Override
        public boolean isMute() {
            return inner.isMute();
        }

        @Override
        public boolean hasBytesBuffered() {
            return inner.hasBytesBuffered();
        }

        @Override
        public boolean hasPendingWrites() {
            return inner.hasPendingWrites();
        }

        @Override
        public long transferFrom(FileChannel file, long position, long count) throws IOException {
            return inner.transferFrom(file, position, count);
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            return inner.write(src);
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            return inner.write(srcs, offset, length);
        }

        @Override
        public long write(ByteBuffer[] srcs) throws IOException {
            return inner.write(srcs);
        }

        @Override
        public boolean isOpen() {
            return inner.isOpen();
        }

        @Override
        public void close() throws IOException {
            inner.close();
        }
    }
}
