package com.jistack.platform.module.authorizer;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 跨服务契约的黄金向量：与租户应用 PlatformSignatureVerifierTest 钉的是同一组字面值。
 *
 * <p>两端各自独立实现 HMAC-SHA256，唯一防漂移的硬保障就是这个测试——任何一端改了
 * canonical string 的分段、大小写或编码，这里就会红，而不是等到线上点「激活」拿到一句 401。
 */
class AppServerSignatureGoldenVectorTest {

    private static final String KEY_ID = "platform";
    private static final String METHOD = "POST";
    private static final String PATH = "/api/platform/tenants/activate";
    private static final String TIMESTAMP = "1730000000";
    private static final String NONCE = "0123456789abcdef0123456789abcdef";
    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final String BODY = "{\"appid\":\"wxd44e7092930e477c\","
            + "\"name\":\"示例市智能制造行业协会\","
            + "\"adminUsername\":\"admin-smia\","
            + "\"adminPassword\":\"Init-2026-pass\"}";

    private static final String BODY_SHA256 = "9c8e34013ce0e99645dfed4a4e2ebe4848538363642ca0b4776de2356048c9a5";
    private static final String SIGNATURE = "7a98f6e634d36671eef14a0ffd290ab811c6af00c03780d5b85aa4be3af9275b";

    @Test
    @DisplayName("body 的 UTF-8 字节长度与 SHA-256 就是文档里那一份（135 字节）")
    void bodyHashMatchesDocumentedVector() {
        byte[] bytes = BODY.getBytes(StandardCharsets.UTF_8);

        assertThat(bytes).hasSize(135);
        assertThat(AppServerSigner.sha256Hex(bytes)).isEqualTo(BODY_SHA256);
    }

    @Test
    @DisplayName("canonical string 是 6 段 \\n 连接、末尾无换行")
    void canonicalStringHasTheDocumentedShape() {
        String canonical = AppServerSigner.canonicalString(
                KEY_ID, METHOD, PATH, TIMESTAMP, NONCE, BODY.getBytes(StandardCharsets.UTF_8));

        assertThat(canonical).isEqualTo("platform\nPOST\n/api/platform/tenants/activate\n"
                + "1730000000\n0123456789abcdef0123456789abcdef\n" + BODY_SHA256);
        assertThat(canonical.split("\n")).hasSize(6);
        assertThat(canonical).doesNotEndWith("\n");
    }

    @Test
    @DisplayName("签名与租户端算出的完全一致")
    void signatureMatchesTenantSide() {
        assertThat(AppServerSigner.signature(SECRET, KEY_ID, METHOD, PATH, TIMESTAMP, NONCE,
                BODY.getBytes(StandardCharsets.UTF_8))).isEqualTo(SIGNATURE);
    }

    @Test
    @DisplayName("改一个字节就换一把签名：签名确实绑住了 body 与路径")
    void signatureIsBoundToBodyAndPath() {
        byte[] bytes = BODY.getBytes(StandardCharsets.UTF_8);
        byte[] tampered = BODY.replace("admin-smia", "admin-evil").getBytes(StandardCharsets.UTF_8);

        assertThat(AppServerSigner.signature(SECRET, KEY_ID, METHOD, PATH, TIMESTAMP, NONCE, tampered))
                .isNotEqualTo(SIGNATURE);
        assertThat(AppServerSigner.signature(SECRET, KEY_ID, "GET", PATH, TIMESTAMP, NONCE, bytes))
                .isNotEqualTo(SIGNATURE);
        assertThat(AppServerSigner.signature(SECRET, KEY_ID, METHOD, PATH + "/x", TIMESTAMP, NONCE, bytes))
                .isNotEqualTo(SIGNATURE);
        assertThat(AppServerSigner.signature("other-secret", KEY_ID, METHOD, PATH, TIMESTAMP, NONCE, bytes))
                .isNotEqualTo(SIGNATURE);
    }

    @Test
    @DisplayName("nonce 形状与租户端一致：16-64 位小写 hex")
    void nonceShapeAgreesWithTenantSide() {
        assertThat(AppServerSigner.isNonceShape(NONCE)).isTrue();
        assertThat(AppServerSigner.isNonceShape("0123456789abcdef")).isTrue();
        assertThat(AppServerSigner.isNonceShape("0123456789ABCDEF")).isFalse();
        assertThat(AppServerSigner.isNonceShape("too-short")).isFalse();
        assertThat(AppServerSigner.isNonceShape(null)).isFalse();
    }
}
