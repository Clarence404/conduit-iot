package dev.conduit.collector.opcua;

import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.CompositeValidator;
import org.eclipse.milo.opcua.sdk.server.identity.UsernameIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.security.DefaultApplicationGroup;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.DefaultClientCertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.MemoryCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.MemoryCertificateStore;
import org.eclipse.milo.opcua.stack.core.security.MemoryTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.RsaSha256CertificateFactory;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;

import java.net.ServerSocket;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 测试用的 OPC UA 服务器：不加密 + 匿名、签名并加密 + 匿名或密码（用户名 reader、密码 secret-1）。
 * 应答里的主机名故意写成解析不了的，与现场常见的情况一样。
 */
public final class FakeOpcUaServer implements AutoCloseable {

    public static final String NAMESPACE = "urn:test:plc;1";
    public final int port;
    public final X509Certificate certificate;
    private final MemoryTrustListManager trust = new MemoryTrustListManager();
    private final OpcUaServer server;
    private final Space space;

    public FakeOpcUaServer(int port) throws Exception {
        this.port = port == 0 ? freePort() : port;
        KeyPair pair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
        certificate = new SelfSignedCertificateBuilder(pair).setCommonName("Test PLC").setApplicationUri("urn:test:server")
                .addDnsName("plc-internal").build();
        RsaSha256CertificateFactory factory = new RsaSha256CertificateFactory() {
            @Override
            protected KeyPair createRsaSha256KeyPair() {
                return pair;
            }

            @Override
            protected X509Certificate[] createRsaSha256CertificateChain(KeyPair keyPair) {
                return new X509Certificate[]{certificate};
            }
        };
        MemoryCertificateQuarantine quarantine = new MemoryCertificateQuarantine();
        DefaultApplicationGroup group = DefaultApplicationGroup.createAndInitialize(trust, new MemoryCertificateStore(),
                factory, new DefaultClientCertificateValidator(trust, quarantine));
        EndpointConfig.Builder base = EndpointConfig.newBuilder().setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
                .setBindAddress("127.0.0.1").setHostname("plc-internal").setBindPort(this.port);
        Set<EndpointConfig> endpoints = new LinkedHashSet<>();
        endpoints.add(base.copy().addTokenPolicies(OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS).build());
        endpoints.add(base.copy().setCertificate(certificate).setSecurityPolicy(SecurityPolicy.Basic256Sha256)
                .setSecurityMode(MessageSecurityMode.SignAndEncrypt).addTokenPolicies(
                        OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS, OpcUaServerConfig.USER_TOKEN_POLICY_USERNAME).build());
        server = new OpcUaServer(OpcUaServerConfig.builder().setApplicationName(LocalizedText.english("Test PLC"))
                .setApplicationUri("urn:test:server").setProductUri("urn:test:server").setEndpoints(endpoints)
                .setCertificateManager(new DefaultCertificateManager(quarantine, group))
                .setIdentityValidator(new CompositeValidator(AnonymousIdentityValidator.INSTANCE, new UsernameIdentityValidator(
                        c -> c.getUsername().equals("reader") && c.getPassword().equals("secret-1")))).build(),
                p -> new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));
        space = new Space(server);
        space.startup();
        server.startup().get(10, TimeUnit.SECONDS);
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    public String url() {
        return "opc.tcp://127.0.0.1:" + port;
    }

    /** 平台上信任它时存的指纹。 */
    public String fingerprint() {
        return Fingerprints.of(certificate);
    }

    /** 相当于在 PLC 上信任采集程序的证书。 */
    public void trust(X509Certificate client) {
        trust.addTrustedCertificate(client);
    }

    /** 建一个文件夹（{@code parent} 为 null 时放在根下）；返回它的节点写法。 */
    public String folder(String parent, String name) {
        return space.folder(parent, name);
    }

    /** 建或改一个变量，节点标识为「文件夹.名称」。 */
    public void put(String folder, String name, Object value) {
        put(folder, name, value, StatusCode.GOOD);
    }

    public void put(String folder, String name, Object value, StatusCode quality) {
        space.put(folder, name, value, quality);
    }

    @Override
    public void close() throws Exception {
        space.shutdown();
        server.shutdown().get(10, TimeUnit.SECONDS);
    }

    private static final class Space extends ManagedNamespaceWithLifecycle {

        private final Map<String, UaFolderNode> folders = new HashMap<>();
        private final Map<String, UaVariableNode> variables = new HashMap<>();

        Space(OpcUaServer server) {
            super(server, NAMESPACE);
        }

        String folder(String parent, String name) {
            UaFolderNode node = new UaFolderNode(getNodeContext(), newNodeId(name), newQualifiedName(name),
                    LocalizedText.english(name));
            getNodeManager().addNode(node);
            folders.put(name, node);
            if (parent == null) {
                node.addReference(new Reference(node.getNodeId(), NodeIds.Organizes, NodeIds.ObjectsFolder.expanded(), false));
            } else {
                folders.get(parent).addOrganizes(node);
            }
            return "ns=" + getNamespaceIndex() + ";s=" + name;
        }

        @SuppressWarnings("deprecation")
        void put(String folder, String name, Object value, StatusCode quality) {
            String id = folder + "." + name;
            UaVariableNode node = variables.computeIfAbsent(id, k -> {
                UaVariableNode n = UaVariableNode.builder(getNodeContext()).setNodeId(newNodeId(k))
                        .setBrowseName(newQualifiedName(name)).setDisplayName(LocalizedText.english(name))
                        .setDataType(NodeIds.BaseDataType).setTypeDefinition(NodeIds.BaseDataVariableType).build();
                getNodeManager().addNode(n);
                folders.get(folder).addOrganizes(n);
                return n;
            });
            node.setValue(new DataValue(new Variant(value), quality, DateTime.now(), DateTime.now()));
        }

        @Override
        public void onDataItemsCreated(List<DataItem> items) {
        }

        @Override
        public void onDataItemsModified(List<DataItem> items) {
        }

        @Override
        public void onDataItemsDeleted(List<DataItem> items) {
        }

        @Override
        public void onMonitoringModeChanged(List<MonitoredItem> items) {
        }
    }
}
