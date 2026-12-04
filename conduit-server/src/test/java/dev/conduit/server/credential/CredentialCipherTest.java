package dev.conduit.server.credential;

import dev.conduit.server.credential.CredentialCipher.Envelope;
import org.junit.jupiter.api.Test;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link CredentialCipher} 的单元测试：解密一侧在测试内按 spec 4.3 的公式独立实现（只用 JCA），从设备持有的
 * 旧明文密钥与盐推导，验证平台加密的报文能被设备侧解开；附加认证数据错误时标签校验失败；nonce 每次不同。
 */
class CredentialCipherTest {

    private static final String OLD_SECRET = "Old-Secret-0123456789abcdefABCDE";
    private static final String SALT = "00112233445566778899aabbccddeeff";

    private final CredentialCipher cipher = new CredentialCipher();

    /** 设备侧：h = hex(SHA-256(salt + 旧密钥))。 */
    private static String deviceSideHash(String salt, String secret) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(sha.digest((salt + secret).getBytes(StandardCharsets.UTF_8)));
    }

    /** 设备侧按协议独立解密：key = SHA-256("conduit-credential-v1:" + h)，AES-256-GCM，aad = deviceKey|id。 */
    private static String deviceSideDecrypt(String salt, String oldSecret, String deviceKey, String id,
                                            Envelope envelope) throws Exception {
        String h = deviceSideHash(salt, oldSecret);
        byte[] key = MessageDigest.getInstance("SHA-256")
                .digest(("conduit-credential-v1:" + h).getBytes(StandardCharsets.UTF_8));
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, Base64.getDecoder().decode(envelope.nonce())));
        c.updateAAD((deviceKey + "|" + id).getBytes(StandardCharsets.UTF_8));
        return new String(c.doFinal(Base64.getDecoder().decode(envelope.ciphertext())), StandardCharsets.UTF_8);
    }

    @Test
    void decryptsWithIndependentImplementation() throws Exception {
        String currentHash = deviceSideHash(SALT, OLD_SECRET);
        Envelope envelope = cipher.encrypt(currentHash, "dk-001", "r-01JTEST", "New-Secret-abcdefghijklmnopqrstu");

        assertThat(Base64.getDecoder().decode(envelope.nonce())).hasSize(12);
        // 密文 = 明文 32 字节 + 16 字节 GCM 标签
        assertThat(Base64.getDecoder().decode(envelope.ciphertext())).hasSize(32 + 16);
        assertThat(deviceSideDecrypt(SALT, OLD_SECRET, "dk-001", "r-01JTEST", envelope))
                .isEqualTo("New-Secret-abcdefghijklmnopqrstu");
        assertThat(CredentialCipher.deriveKey(currentHash)).hasSize(32);
    }

    @Test
    void wrongAadFailsTag() throws Exception {
        String currentHash = deviceSideHash(SALT, OLD_SECRET);
        Envelope envelope = cipher.encrypt(currentHash, "dk-001", "r-01JTEST", "New-Secret-abcdefghijklmnopqrstu");

        assertThatThrownBy(() -> deviceSideDecrypt(SALT, OLD_SECRET, "dk-002", "r-01JTEST", envelope))
                .isInstanceOf(AEADBadTagException.class);
        assertThatThrownBy(() -> deviceSideDecrypt(SALT, OLD_SECRET, "dk-001", "r-01JOTHER", envelope))
                .isInstanceOf(AEADBadTagException.class);
        // 旧密钥不对（派生密钥不同）同样失败
        assertThatThrownBy(() -> deviceSideDecrypt(SALT, "wrong", "dk-001", "r-01JTEST", envelope))
                .isInstanceOf(AEADBadTagException.class);
    }

    @Test
    void nonceIsFreshEachTime() throws Exception {
        String currentHash = deviceSideHash(SALT, OLD_SECRET);
        Envelope a = cipher.encrypt(currentHash, "dk-001", "r-1", "same-secret");
        Envelope b = cipher.encrypt(currentHash, "dk-001", "r-1", "same-secret");

        assertThat(a.nonce()).isNotEqualTo(b.nonce());
        assertThat(a.ciphertext()).isNotEqualTo(b.ciphertext());
    }
}
