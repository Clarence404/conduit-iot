package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link CredentialDecryptor}：测试内按 spec 4.3 的公式用 JCA 加密（平台一侧），再由模拟器解出；附加数据错误时失败。 */
class CredentialDecryptorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SALT = "00112233445566778899aabbccddeeff";

    /** 平台一侧加密，生成与协议一致的下发报文。 */
    static ObjectNode encrypt(String currentSecret, String salt, String deviceKey, String id, String newSecret,
                              long expiresAt) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        String h = HexFormat.of().formatHex(sha.digest((salt + currentSecret).getBytes(StandardCharsets.UTF_8)));
        byte[] key = sha.digest(("conduit-credential-v1:" + h).getBytes(StandardCharsets.UTF_8));
        byte[] nonce = new byte[12];
        new java.security.SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD((deviceKey + "|" + id).getBytes(StandardCharsets.UTF_8));
        byte[] sealed = cipher.doFinal(newSecret.getBytes(StandardCharsets.UTF_8));
        ObjectNode message = JSON.createObjectNode();
        message.put("id", id).put("alg", "A256GCM-SHA256-v1").put("salt", salt)
                .put("nonce", Base64.getEncoder().encodeToString(nonce))
                .put("ciphertext", Base64.getEncoder().encodeToString(sealed))
                .put("ts", System.currentTimeMillis()).put("expiresAt", expiresAt);
        return message;
    }

    @Test
    void decryptsWhatThePlatformEncrypted() throws Exception {
        JsonNode message = encrypt("Old-Secret-0123456789abcdefABCDE", SALT, "dk-001", "r-01JTEST",
                "New-Secret-abcdefghijklmnopqrstu", Long.MAX_VALUE);

        assertThat(CredentialDecryptor.decrypt("Old-Secret-0123456789abcdefABCDE", "dk-001", message))
                .isEqualTo("New-Secret-abcdefghijklmnopqrstu");
    }

    @Test
    void wrongAadOrSecretFailsTheTag() throws Exception {
        ObjectNode message = encrypt("old", SALT, "dk-001", "r-1", "new", Long.MAX_VALUE);

        assertThatThrownBy(() -> CredentialDecryptor.decrypt("old", "dk-002", message))
                .isInstanceOf(GeneralSecurityException.class);
        ObjectNode otherId = message.deepCopy();
        otherId.put("id", "r-2");
        assertThatThrownBy(() -> CredentialDecryptor.decrypt("old", "dk-001", otherId))
                .isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> CredentialDecryptor.decrypt("not-old", "dk-001", message))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void unknownAlgorithmAndMissingFieldsAreRejected() throws Exception {
        ObjectNode message = encrypt("old", SALT, "dk-001", "r-1", "new", Long.MAX_VALUE);
        ObjectNode otherAlg = message.deepCopy();
        otherAlg.put("alg", "ROT13");
        assertThatThrownBy(() -> CredentialDecryptor.decrypt("old", "dk-001", otherAlg))
                .isInstanceOf(GeneralSecurityException.class);
        ObjectNode noNonce = message.deepCopy();
        noNonce.remove("nonce");
        assertThatThrownBy(() -> CredentialDecryptor.decrypt("old", "dk-001", noNonce))
                .isInstanceOf(GeneralSecurityException.class);
    }
}
