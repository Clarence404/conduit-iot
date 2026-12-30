package dev.conduit.collector.opcua;

import dev.conduit.collector.config.OpcUaConfig.Security;
import dev.conduit.collector.config.OpcUaConfig.Server;
import dev.conduit.collector.poll.Connection;
import dev.conduit.collector.poll.ReadError;
import org.eclipse.milo.opcua.sdk.client.DiscoveryClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfigBuilder;
import org.eclipse.milo.opcua.sdk.client.identity.AnonymousProvider;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.UnknownHostException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

/**
 * 到一个 OPC UA 服务器的只读连接（V1.1-C）。用到时才连；请求整体失败就丢掉连接，下次重连。
 * 连不上时 {@value #RETRY_MILLIS} 毫秒内直接返回上次的原因，免得同一个服务器上的几十台设备各等一次超时。
 *
 * <p>证书：加密方式不是「不加密」时，服务器的证书必须与平台上信任过的指纹相同，建立安全通道时再核对一次，
 * 所以没有加密的「列出连接方式」那一步即使被篡改也骗不过去。
 */
public final class OpcUaConnection implements Connection {

    private static final int CONNECT_TIMEOUT_MILLIS = 3000;
    private static final int REQUEST_TIMEOUT_MILLIS = 5000;
    /** 发现 + 建立安全通道 + 登录的总时限。 */
    private static final int LOGIN_TIMEOUT_SECONDS = 10;
    private static final long RETRY_MILLIS = 5000;
    private static final int DEFAULT_BATCH = 500;
    /**
     * 按先后选用。Basic256Sha256 各厂家都支持，所以排第一：实测 Aes256 与 asyncua 的服务器建不起安全通道。
     * 已淘汰的 Basic128Rsa15、Basic256 不用。
     */
    private static final List<SecurityPolicy> POLICIES = List.of(SecurityPolicy.Basic256Sha256,
            SecurityPolicy.Aes256_Sha256_RsaPss, SecurityPolicy.Aes128_Sha256_RsaOaep);
    private static final Logger log = LoggerFactory.getLogger(OpcUaConnection.class);

    private final Server server;
    private final ClientIdentity identity;
    private final Map<String, Account> accounts;
    private final Map<String, NodeId> resolved = new HashMap<>();
    private volatile OpcUaClient client;
    private volatile boolean closed;
    private volatile State state = new State(false, null, null, null, null);
    private NamespaceTable namespaces;
    private int readBatch;
    private int browseBatch;
    private long failedAt;
    private OpcUaException failure;

    /**
     * 连接的情况，报给平台显示。
     *
     * @param connected   现在是否连着
     * @param error       最近一次连不上的原因
     * @param detail      原因的细节（状态码名称）
     * @param certificate 服务器的证书，没有取到为 null
     * @param serverName  服务器自报的名称
     */
    public record State(boolean connected, ReadError error, String detail, X509Certificate certificate, String serverName) {
    }

    public OpcUaConnection(Server server, ClientIdentity identity, Map<String, Account> accounts) {
        this.server = server;
        this.identity = identity;
        this.accounts = accounts;
    }

    public State state() {
        return state;
    }

    /**
     * 读一批节点的值。
     *
     * @return 与 {@code nodes} 一一对应；某个节点读不了只体现在它自己的状态码里
     * @throws OpcUaException 整个请求失败
     */
    public List<DataValue> read(List<String> nodes) throws OpcUaException {
        OpcUaClient c = connected();
        DataValue[] out = new DataValue[nodes.size()];
        List<NodeId> ids = new ArrayList<>(nodes.size());
        List<Integer> positions = new ArrayList<>(nodes.size());
        for (int i = 0; i < out.length; i++) {
            NodeId id = resolve(nodes.get(i));
            if (id == null) {
                out[i] = new DataValue(Variant.NULL_VALUE, new StatusCode(StatusCodes.Bad_NodeIdUnknown), null, null);
            } else {
                ids.add(id);
                positions.add(i);
            }
        }
        for (int from = 0; from < ids.size(); from += readBatch) {
            List<NodeId> part = ids.subList(from, Math.min(ids.size(), from + readBatch));
            List<DataValue> values = call(c.readValuesAsync(0, TimestampsToReturn.Both, part));
            if (values.size() != part.size()) {
                throw dropped(new OpcUaException(ReadError.BAD_REPLY, "Unexpected number of values"));
            }
            for (int i = 0; i < part.size(); i++) {
                out[positions.get(from + i)] = values.get(i);
            }
        }
        return Arrays.asList(out);
    }

    /** 等一个请求的结果；失败时丢掉连接并归到给用户看的原因。 */
    <T> T call(CompletableFuture<T> request) throws OpcUaException {
        try {
            return request.get(REQUEST_TIMEOUT_MILLIS + 1000L, TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw dropped(failure(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw dropped(new OpcUaException(ReadError.TIMEOUT, "interrupted"));
        }
    }

    /** 已连上的客户端，必要时先连。 */
    OpcUaClient connected() throws OpcUaException {
        OpcUaClient c = client;
        if (c != null) {
            return c;
        }
        if (failure != null && System.currentTimeMillis() - failedAt < RETRY_MILLIS) {
            throw failure;
        }
        try {
            c = connect();
        } catch (OpcUaException e) {
            if (failure == null || failure.reason() != e.reason()) {
                log.warn("Cannot connect to OPC UA server {}: {} {}", server.url(), e.reason(),
                        e.getMessage() == null ? "" : e.getMessage());
            }
            failure = e;
            failedAt = System.currentTimeMillis();
            state = new State(false, e.reason(), e.getMessage(), state.certificate(), state.serverName());
            throw e;
        }
        failure = null;
        client = c;
        if (closed) {
            // 停止与连接同时发生：不留下没人管的会话
            close();
            throw new OpcUaException(ReadError.CONNECT_FAILED, "closed");
        }
        state = new State(true, null, null, state.certificate(), state.serverName());
        return c;
    }

    private OpcUaClient connect() throws OpcUaException {
        Account account = null;
        if (server.account() != null) {
            if (server.security() == Security.NONE) {
                // 平台不允许这样存；万一收到也不把密码明文发出去
                throw new OpcUaException(ReadError.LOGIN_UNSUPPORTED, "Password login needs encryption");
            }
            account = accounts.get(server.account().toUpperCase(Locale.ROOT));
            if (account == null) {
                throw new OpcUaException(ReadError.ACCOUNT_MISSING, server.account());
            }
        }
        EndpointDescription endpoint = select(discover(), account != null);
        OpcUaClientConfigBuilder config = OpcUaClientConfig.builder().setEndpoint(endpoint)
                .setApplicationName(LocalizedText.english("Conduit Collector"))
                .setApplicationUri(identity.applicationUri())
                .setRequestTimeout(uint(REQUEST_TIMEOUT_MILLIS))
                // 服务器常把自己的主机名写进应答，与现场填的 IP 不同；身份由证书指纹保证，不靠这一项
                .setSessionEndpointValidationEnabled(false);
        CertificateValidator pinned = (chain, uri, hosts) -> {
            if (chain.isEmpty() || !Fingerprints.of(chain.getFirst()).equals(server.fingerprint())) {
                // 借用一个服务器不会回的状态码，与「服务器不信任我们」区分开
                throw new UaException(StatusCodes.Bad_ApplicationSignatureInvalid, "not the trusted server certificate");
            }
        };
        if (server.security() != Security.NONE) {
            config.setKeyPair(identity.keyPair()).setCertificate(identity.certificate())
                    .setCertificateChain(new X509Certificate[]{identity.certificate()}).setCertificateValidator(pinned);
        }
        config.setIdentityProvider(account == null ? new AnonymousProvider()
                : new UsernameProvider(account.username(), account.password(), pinned));
        OpcUaClient c;
        try {
            c = OpcUaClient.create(config.build(), t -> t.setConnectTimeout(uint(CONNECT_TIMEOUT_MILLIS))
                    .setAcknowledgeTimeout(uint(CONNECT_TIMEOUT_MILLIS)));
        } catch (UaException e) {
            throw failure(e);
        }
        try {
            c.connectAsync().get(LOGIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            namespaces = c.readNamespaceTableAsync().get(REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            resolved.clear();
            limits(c);
            log.info("Connected to OPC UA server {} ({})", server.url(), endpoint.getSecurityPolicyUri());
            return c;
        } catch (ExecutionException | TimeoutException e) {
            c.disconnectAsync();
            throw failure(e);
        } catch (InterruptedException e) {
            c.disconnectAsync();
            Thread.currentThread().interrupt();
            throw new OpcUaException(ReadError.TIMEOUT, "interrupted");
        }
    }

    private List<EndpointDescription> discover() throws OpcUaException {
        try {
            return DiscoveryClient.getEndpoints(server.url(), t -> t.setConnectTimeout(uint(CONNECT_TIMEOUT_MILLIS))
                    .setAcknowledgeTimeout(uint(CONNECT_TIMEOUT_MILLIS))).get(LOGIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            throw failure(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OpcUaException(ReadError.TIMEOUT, "interrupted");
        }
    }

    /** 选出符合加密方式与登录方式的连接方式，并核对证书。 */
    private EndpointDescription select(List<EndpointDescription> all, boolean password) throws OpcUaException {
        MessageSecurityMode mode = switch (server.security()) {
            case NONE -> MessageSecurityMode.None;
            case SIGN -> MessageSecurityMode.Sign;
            case SIGN_AND_ENCRYPT -> MessageSecurityMode.SignAndEncrypt;
        };
        List<SecurityPolicy> policies = server.security() == Security.NONE ? List.of(SecurityPolicy.None) : POLICIES;
        List<EndpointDescription> usable = new ArrayList<>();
        for (SecurityPolicy policy : policies) {
            all.stream().filter(e -> e.getSecurityMode() == mode && policy.getUri().equals(e.getSecurityPolicyUri())
                    && TransportProfile.TCP_UASC_UABINARY.getUri().equals(e.getTransportProfileUri())).forEach(usable::add);
        }
        X509Certificate certificate = all.stream().map(OpcUaConnection::certificate).filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
        String name = all.stream().map(e -> e.getServer() == null || e.getServer().getApplicationName() == null ? null
                : e.getServer().getApplicationName().getText()).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        state = new State(false, state.error(), state.detail(), certificate, name);
        if (usable.isEmpty()) {
            throw new OpcUaException(ReadError.SECURITY_UNSUPPORTED, offered(all));
        }
        UserTokenType token = password ? UserTokenType.UserName : UserTokenType.Anonymous;
        EndpointDescription endpoint = usable.stream().filter(e -> e.getUserIdentityTokens() != null
                        && Arrays.stream(e.getUserIdentityTokens()).anyMatch(t -> t.getTokenType() == token)).findFirst()
                .orElseThrow(() -> new OpcUaException(ReadError.LOGIN_UNSUPPORTED, token.name()));
        if (server.security() != Security.NONE) {
            X509Certificate own = certificate(endpoint);
            if (own == null) {
                throw new OpcUaException(ReadError.BAD_REPLY, "The server sent no certificate");
            }
            state = new State(false, state.error(), state.detail(), own, name);
            if (server.fingerprint() == null) {
                throw new OpcUaException(ReadError.SERVER_CERT_UNTRUSTED, null);
            }
            if (!Fingerprints.of(own).equals(server.fingerprint())) {
                throw new OpcUaException(ReadError.SERVER_CERT_CHANGED, null);
            }
        }
        // 服务器写在里面的往往是它自己的主机名或内网地址，换成现场填的
        return EndpointUtil.updateUrl(endpoint, EndpointUtil.getHost(server.url()), EndpointUtil.getPort(server.url()));
    }

    private static X509Certificate certificate(EndpointDescription e) {
        if (e.getServerCertificate() == null || e.getServerCertificate().isNullOrEmpty()) {
            return null;
        }
        try {
            return CertificateUtil.decodeCertificates(e.getServerCertificate().bytesOrEmpty()).getFirst();
        } catch (UaException | RuntimeException x) {
            return null;
        }
    }

    /** 服务器支持的加密方式，选错时告诉用户。 */
    private static String offered(List<EndpointDescription> all) {
        return String.join(", ", all.stream().map(e -> e.getSecurityMode() + "/"
                + SecurityPolicy.fromUriSafe(e.getSecurityPolicyUri()).map(Enum::name).orElse("?")).distinct().sorted().toList());
    }

    private void limits(OpcUaClient c) {
        UInteger read = null;
        UInteger browse = null;
        try {
            var limits = c.readOperationLimits();
            read = limits.maxNodesPerRead().orElse(null);
            browse = limits.maxNodesPerBrowse().orElse(null);
        } catch (UaException | RuntimeException e) {
            log.debug("Server {} does not tell its limits: {}", server.url(), e.toString());
        }
        readBatch = batch(read);
        browseBatch = Math.min(100, batch(browse));
    }

    /** 服务器声明的上限；0 与没有声明时按缺省。 */
    private static int batch(UInteger limit) {
        return limit == null || limit.longValue() == 0 ? DEFAULT_BATCH : (int) Math.min(DEFAULT_BATCH, limit.longValue());
    }

    int browseBatch() {
        return browseBatch;
    }

    NamespaceTable namespaces() {
        return namespaces;
    }

    /** 把平台上写的节点换成这个服务器当前的编号；写法不对或没有这个命名空间返回 null。
     * 命名空间地址里的分号与百分号按标准转义，Milo 自带的解析不还原，因此自己拆。 */
    NodeId resolve(String node) {
        return resolved.computeIfAbsent(node, n -> {
            String local = n;
            if (n.startsWith("nsu=")) {
                int end = n.indexOf(';');
                UShort index = end < 0 ? null : namespaces.getIndex(n.substring(4, end)
                        .replace("%3B", ";").replace("%3b", ";").replace("%25", "%"));
                if (index == null) {
                    return null;
                }
                local = "ns=" + index + n.substring(end);
            }
            return NodeId.parseSafe(local).orElse(null);
        });
    }

    private OpcUaException dropped(OpcUaException e) {
        OpcUaClient c = client;
        client = null;
        if (c != null) {
            c.disconnectAsync();
        }
        state = new State(false, e.reason(), e.getMessage(), state.certificate(), state.serverName());
        return e;
    }

    /** 把异常归到给用户看的原因。 */
    private static OpcUaException failure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof UnknownHostException || t instanceof java.nio.channels.UnresolvedAddressException) {
                return new OpcUaException(ReadError.CONNECT_FAILED, "Unknown host");
            }
        }
        StatusCode status = UaException.extractStatusCode(e).orElse(null);
        if (status == null) {
            return e instanceof TimeoutException ? new OpcUaException(ReadError.TIMEOUT, null)
                    : new OpcUaException(ReadError.CONNECT_FAILED, e.getClass().getSimpleName());
        }
        long code = status.getValue() & 0xFFFF0000L;
        String name = StatusCodes.lookup(status.getValue()).map(n -> n[0]).orElse(Long.toHexString(status.getValue()));
        return new OpcUaException(reason(code), name);
    }

    private static ReadError reason(long code) {
        if (code == StatusCodes.Bad_Timeout || code == StatusCodes.Bad_RequestTimeout) {
            return ReadError.TIMEOUT;
        }
        if (code == StatusCodes.Bad_SecurityChecksFailed || code == StatusCodes.Bad_CertificateUseNotAllowed
                || code == StatusCodes.Bad_CertificateInvalid || code == StatusCodes.Bad_CertificateUriInvalid
                || code == StatusCodes.Bad_CertificateChainIncomplete || code == StatusCodes.Bad_CertificateUntrusted) {
            return ReadError.NOT_TRUSTED_BY_SERVER;
        }
        if (code == StatusCodes.Bad_ApplicationSignatureInvalid) {
            return ReadError.SERVER_CERT_CHANGED;
        }
        if (code == StatusCodes.Bad_IdentityTokenInvalid || code == StatusCodes.Bad_IdentityTokenRejected
                || code == StatusCodes.Bad_UserAccessDenied) {
            return ReadError.LOGIN_FAILED;
        }
        if (code == StatusCodes.Bad_ConnectionRejected || code == StatusCodes.Bad_ConnectionClosed
                || code == StatusCodes.Bad_TcpEndpointUrlInvalid || code == StatusCodes.Bad_CommunicationError
                || code == StatusCodes.Bad_NotConnected || code == StatusCodes.Bad_ServerNotConnected) {
            return ReadError.CONNECT_FAILED;
        }
        return ReadError.DEVICE_ERROR;
    }

    @Override
    public void close() {
        closed = true;
        OpcUaClient c = client;
        client = null;
        if (c != null) {
            // 不等它：服务器已经没了时要好几秒
            c.disconnectAsync();
        }
        state = new State(false, null, null, state.certificate(), state.serverName());
    }
}
