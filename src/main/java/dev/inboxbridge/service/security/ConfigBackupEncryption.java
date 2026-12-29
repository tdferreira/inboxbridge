package dev.inboxbridge.service.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KEM;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

/** Versioned export envelopes using the JDK's standard cryptographic providers. */
final class ConfigBackupEncryption {
    static final String FORMAT = "inboxbridge-encrypted-config-backup-v2";
    static final String POST_QUANTUM_ALGORITHM = "ML-KEM-768 + AES-256-GCM";
    private static final String PEM_HEADER = "-----BEGIN PUBLIC KEY-----";
    private static final String PEM_FOOTER = "-----END PUBLIC KEY-----";

    private ConfigBackupEncryption() {
    }

    static Recipient recipient(String pem, String requestedAlgorithm) {
        String algorithm = requestedAlgorithm == null ? "ML-KEM-768" : requestedAlgorithm;
        if (!algorithm.equals("ML-KEM-768") && !algorithm.equals("RSA-OAEP-SHA256")) {
            throw new IllegalArgumentException("Backup keyAlgorithm must be ML-KEM-768 or the explicit legacy option RSA-OAEP-SHA256.");
        }
        String text = pem == null ? "" : pem.strip();
        if (text.length() > 16384 || !text.startsWith(PEM_HEADER) || !text.endsWith(PEM_FOOTER)) {
            throw new IllegalArgumentException("An operator-owned X.509 PEM public key is required.");
        }
        try {
            String encoded = text.substring(PEM_HEADER.length(), text.length() - PEM_FOOTER.length())
                    .replaceAll("\\s", "");
            // The parameter-specific factory rejects ML-KEM-512/1024 rather than
            // silently accepting a different security level or a classical key.
            PublicKey key = KeyFactory.getInstance(algorithm.equals("ML-KEM-768") ? algorithm : "RSA")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(encoded)));
            if (key instanceof RSAPublicKey rsa && rsa.getModulus().bitLength() < 3072) {
                throw new IllegalArgumentException("Legacy RSA backup keys must contain at least 3072 bits.");
            }
            return new Recipient(key, algorithm.equals("ML-KEM-768"));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("The backup public key must match keyAlgorithm "
                    + "(ML-KEM-768 by default, or explicit RSA-OAEP-SHA256 with at least 3072 bits).");
        }
    }

    record Recipient(PublicKey publicKey, boolean postQuantum) {
        Envelope encrypt(byte[] plaintext) throws GeneralSecurityException {
            String fingerprint = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(publicKey.getEncoded()));
            SecretKey dataKey;
            byte[] encryptedKey = null;
            byte[] encapsulation = null;
            if (postQuantum) {
                // ML-KEM-768 supplies a fresh, uniformly random 32-byte shared
                // key. Use the KEM API's AES key export; no custom KEM or KDF.
                KEM.Encapsulated encapsulated = KEM.getInstance("ML-KEM-768")
                        .newEncapsulator(publicKey).encapsulate(0, 32, "AES");
                dataKey = encapsulated.key();
                encapsulation = encapsulated.encapsulation();
            } else {
                KeyGenerator generator = KeyGenerator.getInstance("AES");
                generator.init(256);
                dataKey = generator.generateKey();
                Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
                rsa.init(Cipher.ENCRYPT_MODE, publicKey,
                        new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
                encryptedKey = rsa.doFinal(dataKey.getEncoded());
            }
            byte[] nonce = new byte[12];
            new SecureRandom().nextBytes(nonce);
            Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE, dataKey, new GCMParameterSpec(128, nonce));
            if (postQuantum) {
                aes.updateAAD(associatedData(fingerprint));
            }
            return new Envelope(postQuantum ? POST_QUANTUM_ALGORITHM : "RSA-OAEP-SHA256 + AES-256-GCM",
                    fingerprint, encode(encryptedKey), encode(nonce), encode(aes.doFinal(plaintext)),
                    postQuantum ? FORMAT : "inboxbridge-encrypted-config-backup-v1", encode(encapsulation));
        }
    }

    private static byte[] associatedData(String fingerprint) {
        return (FORMAT + "\n" + POST_QUANTUM_ALGORITHM + "\n" + fingerprint).getBytes(StandardCharsets.UTF_8);
    }

    private static String encode(byte[] bytes) {
        return bytes == null ? null : Base64.getEncoder().encodeToString(bytes);
    }

    record Envelope(String algorithm, String fingerprint, String encryptedKey, String nonce,
                    String ciphertext, String format, String encapsulation) {
    }
}
