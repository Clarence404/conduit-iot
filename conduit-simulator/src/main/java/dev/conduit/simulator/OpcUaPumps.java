package dev.conduit.simulator;

import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.DefaultApplicationGroup;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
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

import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 模拟泵房 PLC 的 OPC UA 服务器（V1.1-C），只监听本机：4 台水泵 Pump01～Pump04，各有压力（kPa）、流量、振动、运行状态。
 * 2 号的振动每 20 分钟有 5 分钟质量为「坏」并带着旧值，用来演示「数据质量不好」。
 *
 * <p>同一个端口提供不加密与「签名并加密」两种连接方式。只为演示：接受任何客户端证书，不必另外信任采集程序。
 * 证书每次启动重新生成，因此模拟器重启后，加密的连接会显示「服务器证书变了」，重新信任即可。
 */
final class OpcUaPumps implements AutoCloseable {

    static final String NAMESPACE = "urn:conduit:demo:pumps";
    private static final String URI = "urn:conduit:demo:plc";
    private final OpcUaServer server;
    private final Pumps pumps;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "opcua-pumps");
        t.setDaemon(true);
        return t;
    });

    OpcUaPumps(int port) throws Exception {
        KeyPair pair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
        X509Certificate certificate = new SelfSignedCertificateBuilder(pair).setCommonName("Demo Pump PLC")
                .setOrganization("Conduit IoT").setApplicationUri(URI).addDnsName("localhost").addIpAddress("127.0.0.1").build();
        DefaultApplicationGroup group = DefaultApplicationGroup.createAndInitialize(new MemoryTrustListManager(),
                new MemoryCertificateStore(), new RsaSha256CertificateFactory() {
                    @Override
                    protected KeyPair createRsaSha256KeyPair() {
                        return pair;
                    }

                    @Override
                    protected X509Certificate[] createRsaSha256CertificateChain(KeyPair keyPair) {
                        return new X509Certificate[]{certificate};
                    }
                }, (chain, uri, hosts) -> {
                    // 演示服务器接受任何客户端
                });
        EndpointConfig.Builder base = EndpointConfig.newBuilder().setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
                .setBindAddress("127.0.0.1").setHostname("127.0.0.1").setBindPort(port)
                .addTokenPolicies(OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS);
        server = new OpcUaServer(OpcUaServerConfig.builder().setApplicationName(LocalizedText.english("Demo Pump PLC"))
                .setApplicationUri(URI).setProductUri(URI)
                .setEndpoints(Set.of(base.copy().build(), base.copy().setCertificate(certificate)
                        .setSecurityPolicy(SecurityPolicy.Basic256Sha256).setSecurityMode(MessageSecurityMode.SignAndEncrypt).build()))
                .setCertificateManager(new DefaultCertificateManager(new MemoryCertificateQuarantine(), group))
                .setIdentityValidator(AnonymousIdentityValidator.INSTANCE).build(),
                p -> new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));
        pumps = new Pumps(server);
    }

    void start() throws Exception {
        pumps.startup();
        pumps.update(System.currentTimeMillis());
        server.startup().get(10, TimeUnit.SECONDS);
        timer.scheduleAtFixedRate(() -> pumps.update(System.currentTimeMillis()), 1, 1, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws Exception {
        timer.shutdownNow();
        pumps.shutdown();
        server.shutdown().get(10, TimeUnit.SECONDS);
    }

    /** 2 号水泵的振动传感器此刻是否装作故障。 */
    static boolean sensorFailed(int pump, long now) {
        return pump == 2 && Math.floorMod(now, 20 * 60_000L) >= 15 * 60_000L;
    }

    /** 某台水泵此刻的值，名称 → 值。 */
    static Map<String, Object> values(int pump, long now) {
        double wave = Math.sin(now / 400_000.0 + pump);
        // 3 号每 30 分钟停 5 分钟
        boolean run = pump != 3 || Math.floorMod(now, 30 * 60_000L) < 25 * 60_000L;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("Press", (float) (run ? Math.round((420 + 35 * wave + pump * 8) * 10) / 10.0 : 0));
        out.put("Flow", (float) (run ? Math.round((86 + 9 * wave) * 10) / 10.0 : 0));
        out.put("Vibration", run ? Math.round((1.8 + 0.6 * wave + pump * 0.1) * 100) / 100.0 : 0.0);
        out.put("Run", run);
        return out;
    }

    private static final class Pumps extends ManagedNamespaceWithLifecycle {

        private static final int COUNT = 4;
        private final Map<String, UaVariableNode> nodes = new LinkedHashMap<>();

        Pumps(OpcUaServer server) {
            super(server, NAMESPACE);
            getLifecycleManager().addStartupTask(this::build);
        }

        @SuppressWarnings("deprecation")
        private void build() {
            UaFolderNode root = folder("PumpHouse", null);
            for (int pump = 1; pump <= COUNT; pump++) {
                String key = "Pump0" + pump;
                UaFolderNode folder = folder(key, root);
                for (String name : values(pump, 0).keySet()) {
                    UaVariableNode n = UaVariableNode.builder(getNodeContext()).setNodeId(newNodeId(key + "." + name))
                            .setBrowseName(newQualifiedName(name)).setDisplayName(LocalizedText.english(name))
                            .setDataType(NodeIds.BaseDataType).setTypeDefinition(NodeIds.BaseDataVariableType).build();
                    getNodeManager().addNode(n);
                    folder.addOrganizes(n);
                    nodes.put(key + "." + name, n);
                }
            }
        }

        private UaFolderNode folder(String name, UaFolderNode parent) {
            UaFolderNode n = new UaFolderNode(getNodeContext(), newNodeId(name), newQualifiedName(name), LocalizedText.english(name));
            getNodeManager().addNode(n);
            if (parent == null) {
                n.addReference(new Reference(n.getNodeId(), NodeIds.Organizes, NodeIds.ObjectsFolder.expanded(), false));
            } else {
                parent.addOrganizes(n);
            }
            return n;
        }

        void update(long now) {
            for (int pump = 1; pump <= COUNT; pump++) {
                int p = pump;
                values(pump, now).forEach((name, value) -> {
                    StatusCode quality = name.equals("Vibration") && sensorFailed(p, now)
                            ? new StatusCode(StatusCodes.Bad_SensorFailure) : StatusCode.GOOD;
                    nodes.get("Pump0" + p + "." + name).setValue(new DataValue(new Variant(value), quality, DateTime.now(), DateTime.now()));
                });
            }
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
