package dev.conduit.collector.opcua;

import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Period;

/**
 * 采集程序自己的证书（V1.1-C）：第一次用到 OPC UA 时生成，存在数据目录的 {@code opcua/identity.p12}，
 * 另存一份只含证书的 {@code opcua/collector.der} 供导入到 PLC。现场要在 PLC 上信任它，所以必须一直用同一份：
 * 文件损坏时报错，不悄悄换一份新的。
 */
public record ClientIdentity(KeyPair keyPair, X509Certificate certificate, String applicationUri) {

    private static final String ALIAS = "collector";
    /** 只为满足文件格式；私钥靠数据目录的访问权限保护，与同目录旁的网关密钥一样。 */
    private static final char[] STORE_PASSWORD = "collector".toCharArray();
    private static final Logger log = LoggerFactory.getLogger(ClientIdentity.class);

    /**
     * 读取，没有时生成。
     *
     * @param dataDir   数据目录
     * @param deviceKey 网关的 Key，写进证书名称，方便在 PLC 上辨认
     */
    public static ClientIdentity loadOrCreate(Path dataDir, String deviceKey) throws IOException, GeneralSecurityException {
        Path dir = dataDir.resolve("opcua");
        Path file = dir.resolve("identity.p12");
        KeyStore store = KeyStore.getInstance("PKCS12");
        if (Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                store.load(in, STORE_PASSWORD);
            }
            X509Certificate certificate = (X509Certificate) store.getCertificate(ALIAS);
            PrivateKey key = (PrivateKey) store.getKey(ALIAS, STORE_PASSWORD);
            return new ClientIdentity(new KeyPair(certificate.getPublicKey(), key), certificate,
                    CertificateUtil.getSanUri(certificate).orElseThrow(() -> new IOException(file + " has no application URI")));
        }
        String uri = "urn:conduit:collector:" + deviceKey;
        KeyPair pair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
        X509Certificate certificate;
        try {
            certificate = new SelfSignedCertificateBuilder(pair).setCommonName("Conduit Collector " + deviceKey)
                    .setOrganization("Conduit IoT").setApplicationUri(uri).addDnsName(hostName())
                    .setValidityPeriod(Period.ofYears(20)).build();
        } catch (Exception e) {
            throw new GeneralSecurityException("Cannot create the OPC UA certificate", e);
        }
        store.load(null, null);
        store.setKeyEntry(ALIAS, pair.getPrivate(), STORE_PASSWORD, new X509Certificate[]{certificate});
        Files.createDirectories(dir);
        Files.write(dir.resolve("collector.der"), certificate.getEncoded());
        // 先写临时文件：写到一半断电不能留下一份打不开的
        Path tmp = dir.resolve("identity.p12.tmp");
        try (OutputStream out = Files.newOutputStream(tmp)) {
            store.store(out, STORE_PASSWORD);
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        log.info("Created the OPC UA certificate of this collector, trust it on the servers: {}", dir.resolve("collector.der"));
        return new ClientIdentity(pair, certificate, uri);
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "localhost";
        }
    }

    /** 自己证书的指纹，在 PLC 上核对用。 */
    public String fingerprint() {
        return Fingerprints.of(certificate);
    }

    @Override
    public String toString() {
        return "ClientIdentity[" + applicationUri + "]";
    }
}
