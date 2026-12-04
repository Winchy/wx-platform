package com.jistack.platform.module.authorizer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jistack.platform.common.config.AppServerProperties;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 调用租户应用后端（association/server）的 {@code /api/platform/**}。
 *
 * <p>不用 {@code WechatClientFactory} 那个共享 RestTemplate：它的 30 秒读超时是为「上传代码」调的，
 * 建租户是同步等一次 BCrypt，超时口径完全不同，而且对端根本不是微信。
 *
 * <p>也不用 {@code RestTemplate + SimpleClientHttpRequestFactory}（即 {@code HttpURLConnection}）：
 * 实测 401 的响应体读不出来——{@code getErrorStream()} 返回空，换不抛异常的 ErrorHandler 又一直读到超时
 * （JDK 在 401 上会走一遍认证重试逻辑）。而 401 恰恰是这一跳最需要看正文的状态：
 * 「签名校验失败」还是「时间戳超出允许范围」全在响应体里，丢了就只能让人去猜是哪台机器的密钥没配对。
 * {@code java.net.http.HttpClient} 对任意状态码都能读到正文，且不需要新依赖。
 *
 * <p>签名与发送共用同一份字节（见 {@link AppServerSigner}）：只序列化一次，绝不「签 A 发 B」。
 *
 * <p>日志只出现 appid、远端 code、tenantCode、耗时。请求体（含管理员初始口令）不进任何 logger，
 * 也不进任何异常的 message。
 */
@Slf4j
@Component
public class TenantAppClient {

    /** 同时用于请求 URI 与 canonical string：两者不一致就永远验不过。 */
    static final String ACTIVATE_PATH = "/api/platform/tenants/activate";

    static String adminPasswordPath(String appid) {
        return "/api/platform/tenants/" + appid + "/admin-password";
    }

    private static final String HEADER_KEY_ID = "X-Platform-Key-Id";
    private static final String HEADER_TIMESTAMP = "X-Platform-Timestamp";
    private static final String HEADER_NONCE = "X-Platform-Nonce";
    private static final String HEADER_SIGNATURE = "X-Platform-Signature";
    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final int NO_ENVELOPE_CODE = Integer.MIN_VALUE;

    private final AppServerProperties properties;
    private final HttpClient httpClient;
    private final Duration readTimeout;
    private final ObjectMapper objectMapper;

    public TenantAppClient(AppServerProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.readTimeout = properties.readTimeout() == null ? Duration.ofSeconds(15) : properties.readTimeout();
        Duration connect = properties.connectTimeout() == null ? Duration.ofSeconds(3) : properties.connectTimeout();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connect)
                // 钉在 1.1：这一跳要靠 Content-Length 定长（对端按原始字节算 SHA-256），
                // 别让协议协商在某个只支持 1.1 的反代上变成一句难查的「验签失败」。
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * 开通命令。{@code toString()} 手写而不是用 record 的默认实现：
     * Spring 与任何一次 {@code log.info("payload={}", command)} 都会把它打进日志。
     */
    public record ActivateCommand(String appid, String name, String code, String adminUsername,
                                  String adminPassword, String adminNickname,
                                  String shortName, String logoText, String logoUrl, String slogan) {

        @Override
        public String toString() {
            return "ActivateCommand[appid=" + appid + ", name=" + name + ", code=" + code
                    + ", adminUsername=" + adminUsername + ", adminPassword=<redacted>"
                    + ", adminNickname=" + adminNickname + ", shortName=" + shortName
                    + ", logoText=" + logoText + ", logoUrl=" + logoUrl + ", slogan=" + slogan + "]";
        }
    }

    public record TenantActivation(Long tenantId, String tenantCode, String tenantName,
                                   String adminUsername, String adminRole,
                                   boolean alreadyActivated, boolean adminCreated, String adminLoginUrl) {
    }

    public record AdminPasswordReset(Long tenantId, String tenantCode, String adminUsername) {
    }

    public TenantActivation activate(ActivateCommand command) {
        ObjectNode payload = objectMapper.createObjectNode();
        put(payload, "appid", command.appid());
        put(payload, "name", command.name());
        put(payload, "code", command.code());
        put(payload, "adminUsername", command.adminUsername());
        put(payload, "adminPassword", command.adminPassword());
        put(payload, "adminNickname", command.adminNickname());
        put(payload, "shortName", command.shortName());
        put(payload, "logoText", command.logoText());
        put(payload, "logoUrl", command.logoUrl());
        put(payload, "slogan", command.slogan());

        JsonNode data = exchange(ACTIVATE_PATH, payload, command.appid()).path("data");
        return new TenantActivation(
                data.path("tenantId").isNumber() ? data.path("tenantId").asLong() : null,
                text(data.path("tenantCode")),
                text(data.path("tenantName")),
                text(data.path("adminUsername")),
                text(data.path("adminRole")),
                data.path("alreadyActivated").asBoolean(false),
                data.path("adminCreated").asBoolean(false),
                text(data.path("adminLoginUrl")));
    }

    /**
     * 重置管理员口令。口令同样是明文过这一跳，链路安全前提与激活一致（https 或同 VPC 内网）。
     *
     * @param adminUsername 可空：租户端缺省重置该租户第一个启用的 ADMIN
     */
    public AdminPasswordReset resetAdminPassword(String appid, String adminPassword, String adminUsername) {
        ObjectNode payload = objectMapper.createObjectNode();
        put(payload, "adminPassword", adminPassword);
        put(payload, "adminUsername", adminUsername);

        JsonNode data = exchange(adminPasswordPath(appid), payload, appid).path("data");
        return new AdminPasswordReset(
                data.path("tenantId").isNumber() ? data.path("tenantId").asLong() : null,
                text(data.path("tenantCode")),
                text(data.path("adminUsername")));
    }

    private JsonNode exchange(String path, ObjectNode payload, String appid) {
        URI uri = endpoint(path);
        byte[] body;
        try {
            // 只序列化这一次：签名的字节 = 发出去的字节。
            body = objectMapper.writeValueAsBytes(payload);
        } catch (Exception ex) {
            throw AppServerException.noResponse("请求体序列化失败", ex);
        }
        String timestamp = Long.toString(System.currentTimeMillis() / 1000L);
        String nonce = UUID.randomUUID().toString().replace("-", "");
        if (!AppServerSigner.isNonceShape(nonce)) {
            throw new IllegalStateException("nonce 形状不合法：" + nonce);
        }
        String keyId = StringUtils.hasText(properties.keyId()) ? properties.keyId() : "platform";

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(readTimeout)
                // charset 必须显式：租户端按原始字节算 SHA-256，编码谈不拢就永远对不上
                .header("Content-Type", "application/json;charset=UTF-8")
                .header(HEADER_KEY_ID, keyId)
                .header(HEADER_TIMESTAMP, timestamp)
                .header(HEADER_NONCE, nonce)
                .header(HEADER_SIGNATURE, AppServerSigner.signature(properties.secret(), keyId,
                        "POST", path, timestamp, nonce, body));
        // 这里不能自己加 Content-Length：它是 java.net.http 的受限头，定了会直接抛 IllegalArgumentException；
        // 定长字节数组由 JDK 补，形状和手写一致。
        HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();

        long started = System.nanoTime();
        Response response = send(request, uri, appid);
        long elapsed = (System.nanoTime() - started) / 1_000_000L;
        if (!StringUtils.hasText(response.body())) {
            log.warn("租户应用后端返回空响应体 appid={} status={} 耗时={}ms", appid, response.status(), elapsed);
            throw new AppServerException(response.status(),
                    "协会应用后端返回 HTTP " + response.status() + "，且没有响应体");
        }
        return interpret(response.body(), response.status(), appid, elapsed);
    }

    private Response send(HttpRequest request, URI uri, String appid) {
        try {
            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            // 状态码不能决定成败（对端把非 400/401/403/404/409 的错误放在 HTTP 200 里回），
            // 但空正文时它是唯一线索，所以带上它。
            return new Response(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException ex) {
            // 与「连不上」分开写：建租户要同步等一次 BCrypt，15 秒没回是慢，不是网络断了
            log.warn("租户应用后端响应超时 appid={} host={} timeout={}", appid, uri.getHost(), readTimeout);
            throw AppServerException.noResponse(
                    "协会应用后端 " + uri.getHost() + uri.getPath() + " 在 " + readTimeout.getSeconds()
                            + " 秒内没有响应，请稍后重试（开通动作是幂等的，重试不会建出两个租户）", ex);
        } catch (IOException ex) {
            // 原样抛会被 GlobalExceptionHandler 翻译成一句微信味的 502
            log.warn("连不上租户应用后端 appid={} host={}: {}", appid, uri.getHost(), ex.toString());
            throw AppServerException.noResponse(
                    "连不上协会应用后端 " + uri.getHost() + uri.getPath() + "：" + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw AppServerException.noResponse("等待协会应用后端响应时被中断：" + uri.getPath(), ex);
        }
    }

    private record Response(int status, String body) {
    }

    private JsonNode interpret(String raw, int status, String appid, long elapsedMillis) {
        JsonNode envelope;
        try {
            envelope = objectMapper.readTree(raw);
        } catch (Exception ex) {
            // 中间网关返回 HTML 错误页时走这里：原文截断，别把整页塞进日志
            log.warn("租户应用后端响应不是 JSON appid={} status={} 耗时={}ms", appid, status, elapsedMillis);
            throw AppServerException.noResponse("协会应用后端的响应不是 JSON（HTTP " + status + "）：" + preview(raw), ex);
        }
        if (!envelope.hasNonNull("code")) {
            log.warn("租户应用后端响应缺少 code appid={} status={} 耗时={}ms", appid, status, elapsedMillis);
            throw AppServerException.noResponse("协会应用后端的响应缺少 code 字段（HTTP " + status + "）：" + preview(raw));
        }
        int code = envelope.path("code").asInt(NO_ENVELOPE_CODE);
        String message = envelope.path("message").asText("");
        if (code != 0) {
            log.warn("租户应用后端拒绝 appid={} code={} message={} 耗时={}ms", appid, code, message, elapsedMillis);
            throw new AppServerException(code, message.isEmpty() ? preview(raw) : message);
        }
        log.info("租户应用后端受理 appid={} 耗时={}ms", appid, elapsedMillis);
        return envelope;
    }

    /**
     * 配置错误在本地就拦下来：缺密钥也能发出一个「格式正确」的请求，对端只会回一句签名校验失败，
     * 看日志的人根本想不到是环境变量没配。
     */
    private URI endpoint(String path) {
        if (!Boolean.TRUE.equals(properties.enabled())) {
            throw new AppServerException(AppServerException.NO_RESPONSE,
                    "激活功能未启用：platform.app-server.enabled=false（环境变量 PLATFORM_APP_SERVER_ENABLED）");
        }
        if (!StringUtils.hasText(properties.baseUrl())) {
            throw new AppServerException(AppServerException.NO_RESPONSE,
                    "缺少配置：platform.app-server.base-url（环境变量 PLATFORM_APP_SERVER_BASE_URL）");
        }
        if (!StringUtils.hasText(properties.secret())) {
            throw new AppServerException(AppServerException.NO_RESPONSE,
                    "缺少配置：platform.app-server.secret（环境变量 PLATFORM_APP_SERVER_SECRET，"
                            + "必须与租户端 app.platform.secret 逐字一致）");
        }
        URI base;
        try {
            base = URI.create(properties.baseUrl().trim());
        } catch (IllegalArgumentException ex) {
            throw new AppServerException(AppServerException.NO_RESPONSE,
                    "platform.app-server.base-url 不是合法 URI：" + preview(properties.baseUrl()), ex);
        }
        String scheme = base.getScheme() == null ? "" : base.getScheme().toLowerCase();
        if (!"https".equals(scheme) && !isPrivateHost(base.getHost())) {
            // 初始口令在这一跳是明文：公网地址走 http 等于把口令交给沿途每一台设备
            throw new AppServerException(AppServerException.NO_RESPONSE,
                    "platform.app-server.base-url 走的是非加密连接且主机不是内网地址：" + preview(properties.baseUrl())
                            + "。请改用 https，或同 VPC 的 RFC1918 地址（见 PLATFORM_APP_SERVER_BASE_URL）");
        }
        String trimmed = properties.baseUrl().trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return URI.create(trimmed + path);
    }

    /** 只认字面量，不做 DNS：把「解析出来的地址是不是内网」交给运维去保证。 */
    private static boolean isPrivateHost(String host) {
        if (!StringUtils.hasText(host)) {
            return false;
        }
        String plain = host.trim();
        if ("localhost".equalsIgnoreCase(plain) || plain.endsWith(".localhost")) {
            return true;
        }
        boolean ipv4 = IPV4.matcher(plain).matches();
        boolean ipv6Literal = plain.indexOf(':') >= 0 && plain.chars().allMatch(c -> "0123456789abcdefABCDEF:.".indexOf(c) >= 0);
        if (!ipv4 && !ipv6Literal) {
            return false;
        }
        try {
            java.net.InetAddress address = java.net.InetAddress.getByName(plain);
            return address.isLoopbackAddress() || address.isSiteLocalAddress();
        } catch (Exception ex) {
            return false;
        }
    }

    private static void put(ObjectNode node, String field, String value) {
        if (StringUtils.hasText(value)) {
            node.put(field, value);
        }
    }

    /** 缺失与 JSON null 都读成 null：Jackson 的 {@code NullNode.asText()} 会给回字符串 "null"，
     *  没配后台地址时界面会拿到一个显示成 null 的链接。 */
    private static String text(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node.asText();
    }

    private static String preview(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "<空>";
        }
        String flat = raw.replaceAll("\\s+", " ").trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }
}
