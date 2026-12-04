package com.jistack.platform.module.authorizer;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jistack.platform.common.config.AppServerProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 平台 → 租户应用后端这一跳的线上形状：签名的字节就是发出去的字节、Content-Type 带 charset、
 * 成败只看信封 code（对端会把非 400/401/403/404/409 的错误放在 HTTP 200 里返回），
 * 以及初始口令在任何日志行里都不出现。
 */
class TenantAppClientContractTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final String KEY_ID = "platform";
    private static final String APPID = "wxd44e7092930e477c";
    private static final String PASSWORD = "Init-2026-pass";
    private static final String SUCCESS_ENVELOPE = "{\"code\":0,\"message\":\"success\",\"data\":{"
            + "\"tenantId\":4,\"tenantCode\":\"mpd44e7092930e477c\",\"tenantName\":\"示例市智能制造行业协会\","
            + "\"wxAppid\":\"" + APPID + "\",\"tenantStatus\":1,\"adminUsername\":\"admin-smia\","
            + "\"adminRole\":\"ADMIN\",\"mustChangePassword\":1,\"alreadyActivated\":false,\"adminCreated\":true}}";

    private MockWebServer server;
    private ObjectMapper json;

    @BeforeEach
    void start() throws Exception {
        server = new MockWebServer();
        server.start();
        json = new ObjectMapper();
    }

    @AfterEach
    void stop() throws Exception {
        server.shutdown();
    }

    private TenantAppClient client() {
        return clientWith(new AppServerProperties(true, server.url("/").toString(), SECRET, KEY_ID,
                Duration.ofSeconds(2), Duration.ofSeconds(5)));
    }

    private TenantAppClient clientWith(AppServerProperties properties) {
        return new TenantAppClient(properties, json);
    }

    private static TenantAppClient.ActivateCommand command() {
        return new TenantAppClient.ActivateCommand(APPID, "示例市智能制造行业协会", null,
                "admin-smia", PASSWORD, null, "智造协会", "智", null, "连接政企 · 服务会员");
    }

    private void serve(int status, String body) {
        server.enqueue(new MockResponse().setResponseCode(status)
                .addHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(body));
    }

    @Test
    @DisplayName("发出去的请求：签名覆盖的就是这份字节，且带 Content-Length 与显式 charset")
    void signsExactlyTheBytesItSends() throws Exception {
        serve(200, SUCCESS_ENVELOPE);

        client().activate(command());

        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        assertThat(request.getPath()).isEqualTo(TenantAppClient.ACTIVATE_PATH);
        assertThat(request.getHeader("Content-Type")).isEqualTo("application/json;charset=UTF-8");

        byte[] body = request.getBody().readByteArray();
        assertThat(request.getHeader("Content-Length")).isEqualTo(String.valueOf(body.length));
        assertThat(new String(body, StandardCharsets.UTF_8))
                .contains("\"appid\":\"" + APPID + "\"")
                .contains("\"adminUsername\":\"admin-smia\"")
                // 空字段不该发出去（logoUrl/slogan 之外的 null）
                .doesNotContain("logoUrl");

        assertThat(request.getHeader("X-Platform-Key-Id")).isEqualTo(KEY_ID);
        String timestamp = request.getHeader("X-Platform-Timestamp");
        assertThat(Long.parseLong(timestamp))
                .isBetween(System.currentTimeMillis() / 1000L - 30, System.currentTimeMillis() / 1000L + 5);
        String nonce = request.getHeader("X-Platform-Nonce");
        assertThat(AppServerSigner.isNonceShape(nonce)).isTrue();
        // 按线上的字节复算一遍：换任何一个字符都会不一致
        assertThat(AppServerSigner.signature(SECRET, KEY_ID, "POST", request.getPath(), timestamp, nonce, body))
                .isEqualTo(request.getHeader("X-Platform-Signature"));
    }

    @Test
    @DisplayName("成功信封 → 记录 tenantCode 与 alreadyActivated/adminCreated")
    void mapsSuccessEnvelope() {
        serve(200, SUCCESS_ENVELOPE);

        TenantAppClient.TenantActivation activation = client().activate(command());

        assertThat(activation.tenantId()).isEqualTo(4L);
        assertThat(activation.tenantCode()).isEqualTo("mpd44e7092930e477c");
        assertThat(activation.adminUsername()).isEqualTo("admin-smia");
        assertThat(activation.adminRole()).isEqualTo("ADMIN");
        assertThat(activation.alreadyActivated()).isFalse();
        assertThat(activation.adminCreated()).isTrue();
    }

    @Test
    @DisplayName("HTTP 200 但信封 code=500 仍是失败（对端 GlobalExceptionHandler 的怪癖）")
    void envelopeCodeDecidesNotHttpStatus() {
        serve(200, "{\"code\":500,\"message\":\"服务器内部错误: Duplicate entry\"}");

        assertThatThrownBy(() -> client().activate(command()))
                .isInstanceOf(AppServerException.class)
                .hasMessageContaining("Duplicate entry")
                .extracting("remoteCode").isEqualTo(500);
    }

    @Test
    @DisplayName("4xx 也要读响应体：401 是签名被拒，409 是用户名重了")
    void readsEnvelopeFromBodyOnErrorStatus() {
        serve(401, "{\"code\":401,\"message\":\"签名校验失败\"}");
        assertThatThrownBy(() -> client().activate(command()))
                .isInstanceOf(AppServerException.class)
                .hasMessageContaining("签名校验失败")
                .extracting("remoteCode").isEqualTo(401);

        serve(409, "{\"code\":409,\"message\":\"该用户名已存在\"}");
        assertThatThrownBy(() -> client().activate(command()))
                .isInstanceOf(AppServerException.class)
                .extracting("remoteCode").isEqualTo(409);
    }

    @Test
    @DisplayName("错误状态没有响应体时给出状态码，而不是空消息")
    void emptyErrorBodyStillExplainsItself() {
        server.enqueue(new MockResponse().setResponseCode(403));

        assertThatThrownBy(() -> client().activate(command()))
                .isInstanceOf(AppServerException.class)
                .hasMessageContaining("HTTP 403")
                .extracting("remoteCode").isEqualTo(403);
    }

    @Test
    @DisplayName("中间网关回 HTML 时留一份截断原文，不崩")
    void nonJsonResponseIsPreviewed() {
        server.enqueue(new MockResponse().setResponseCode(502)
                .addHeader("Content-Type", "text/html")
                .setBody("<html><body>502 Bad Gateway from nginx</body></html>"));

        assertThatThrownBy(() -> client().activate(command()))
                .isInstanceOf(AppServerException.class)
                .hasMessageContaining("不是 JSON")
                .extracting("remoteCode").isEqualTo(AppServerException.NO_RESPONSE);
    }

    @Test
    @DisplayName("连不上时包装成 AppServerException，别被全局处理器翻译成一句微信味的 502")
    void transportFailureIsWrapped() {
        TenantAppClient unreachable = clientWith(new AppServerProperties(true,
                "http://localhost:1", SECRET, KEY_ID, Duration.ofSeconds(1), Duration.ofSeconds(1)));

        assertThatThrownBy(() -> unreachable.activate(command()))
                .isInstanceOf(AppServerException.class)
                .hasMessageContaining("连不上协会应用后端")
                .extracting("remoteCode").isEqualTo(AppServerException.NO_RESPONSE);
    }

    @Test
    @DisplayName("未启用 / 缺地址 / 缺密钥：一个请求都不发，报错文案点名环境变量")
    void refusesBeforeAnyHttpCallWhenUnconfigured() {
        AppServerProperties disabled = new AppServerProperties(false,
                server.url("/").toString(), SECRET, KEY_ID, Duration.ofSeconds(2), Duration.ofSeconds(5));
        assertThatThrownBy(() -> clientWith(disabled).activate(command()))
                .isInstanceOf(AppServerException.class)
                .hasMessageContaining("PLATFORM_APP_SERVER_ENABLED");

        AppServerProperties noUrl = new AppServerProperties(true, "", SECRET, KEY_ID,
                Duration.ofSeconds(2), Duration.ofSeconds(5));
        assertThatThrownBy(() -> clientWith(noUrl).activate(command()))
                .isInstanceOf(AppServerException.class)
                .hasMessageContaining("PLATFORM_APP_SERVER_BASE_URL");

        AppServerProperties noSecret = new AppServerProperties(true,
                server.url("/").toString(), "", KEY_ID, Duration.ofSeconds(2), Duration.ofSeconds(5));
        assertThatThrownBy(() -> clientWith(noSecret).activate(command()))
                .isInstanceOf(AppServerException.class)
                .hasMessageContaining("PLATFORM_APP_SERVER_SECRET");

        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    @DisplayName("非 https 且主机不是内网字面量 → 拒绝发送（初始口令不能躺在公网链路上）")
    void refusesPlainHttpToPublicHost() {
        AppServerProperties plainPublic = new AppServerProperties(true,
                "http://app.example.com", SECRET, KEY_ID, Duration.ofSeconds(2), Duration.ofSeconds(5));

        assertThatThrownBy(() -> clientWith(plainPublic).activate(command()))
                .isInstanceOf(AppServerException.class)
                .hasMessageContaining("非加密连接");

        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    @DisplayName("重置口令走同一个签名路径，且路径就是被签名的那一个")
    void resetPasswordSignsItsOwnPath() throws Exception {
        serve(200, "{\"code\":0,\"message\":\"success\",\"data\":{\"tenantId\":4,"
                + "\"tenantCode\":\"mpd44e7092930e477c\",\"adminUsername\":\"admin-smia\",\"passwordChanged\":true}}");

        TenantAppClient.AdminPasswordReset result = client().resetAdminPassword(APPID, "Rotated-2026-pass", null);

        assertThat(result.tenantCode()).isEqualTo("mpd44e7092930e477c");
        assertThat(result.adminUsername()).isEqualTo("admin-smia");

        RecordedRequest request = server.takeRequest();
        String path = TenantAppClient.adminPasswordPath(APPID);
        assertThat(request.getPath()).isEqualTo(path);
        byte[] body = request.getBody().readByteArray();
        assertThat(AppServerSigner.signature(SECRET, KEY_ID, "POST", path,
                request.getHeader("X-Platform-Timestamp"), request.getHeader("X-Platform-Nonce"), body))
                .isEqualTo(request.getHeader("X-Platform-Signature"));
        assertThat(new String(body, StandardCharsets.UTF_8)).doesNotContain("adminUsername");
    }

    @Test
    @DisplayName("成功与失败都不把初始口令写进日志")
    void neverLogsTheInitialPassword() {
        Logger logger = (Logger) LoggerFactory.getLogger(TenantAppClient.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            serve(200, SUCCESS_ENVELOPE);
            client().activate(command());

            serve(409, "{\"code\":409,\"message\":\"该用户名已存在\"}");
            assertThatThrownBy(() -> client().activate(command())).isInstanceOf(AppServerException.class);

            assertThat(appender.list).isNotEmpty();
            assertThat(appender.list)
                    .allSatisfy(event -> assertThat(event.getFormattedMessage()).doesNotContain(PASSWORD));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    @DisplayName("命令对象的 toString 不含口令（Spring 与顺手一打的日志都会调它）")
    void commandToStringRedactsPassword() {
        assertThat(command().toString()).doesNotContain(PASSWORD).contains("admin-smia");
    }
}
