package com.jistack.platform.module.authorizer;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 平台 → 租户应用后端的 HMAC-SHA256 签名。
 *
 * <p>canonical string 与租户端 {@code com.association.platform.PlatformSignatureVerifier} 必须逐字节一致，
 * 两边各有一个测试钉住同一组黄金向量（AppServerSignatureGoldenVectorTest / PlatformSignatureVerifierTest），
 * 任何一端改动都会让对侧的测试变红。形状：
 *
 * <pre>
 * keyId \n METHOD(大写) \n PATH(原样，不含 query) \n timestamp(秒) \n nonce \n lowercaseHex(SHA-256(bodyBytes))
 * </pre>
 *
 * <p>第六段是 <b>请求体原始字节</b> 的哈希，不是重新序列化后的对象的哈希——所以调用方必须把
 * {@code writeValueAsBytes} 的那一份数组同时用于签名与发送。
 */
final class AppServerSigner {

    /** 与租户端一致：16-64 位小写 hex。 */
    private static final Pattern NONCE = Pattern.compile("^[0-9a-f]{16,64}$");

    private AppServerSigner() {
    }

    static String canonicalString(String keyId, String method, String path,
                                  String timestamp, String nonce, byte[] body) {
        return keyId + "\n" + method.toUpperCase(Locale.ROOT) + "\n" + path + "\n"
                + timestamp + "\n" + nonce + "\n" + toHex(sha256(body));
    }

    static String signature(String secret, String keyId, String method, String path,
                            String timestamp, String nonce, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return toHex(mac.doFinal(canonicalString(keyId, method, path, timestamp, nonce, body)
                    .getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException | IllegalArgumentException ex) {
            throw new IllegalStateException("平台签名计算失败", ex);
        }
    }

    static boolean isNonceShape(String nonce) {
        return nonce != null && NONCE.matcher(nonce).matches();
    }

    static String sha256Hex(byte[] body) {
        return toHex(sha256(body));
    }

    private static byte[] sha256(byte[] body) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(body);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static String toHex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
