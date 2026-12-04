package com.jistack.platform.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 租户应用后端（association/server）的地址与共享密钥。
 *
 * <p>独立于 {@link PlatformProperties}，理由与 {@link SmsProperties} 相同：那棵树的构造点
 * 散落十几处（含测试），加一个分量就得全跟着改。
 *
 * <p>密钥只从环境变量进来，不落库：平台库里已经有微信主密钥，再存一份「能建管理员」的凭据
 * 等于把两条越权路径放在同一个备份里。
 *
 * @param enabled        false 时激活按钮直接报错，不发任何请求
 * @param baseUrl        如 https://app.example.com；非 https 时主机必须是回环或私网地址
 * @param secret         与租户端 app.platform.secret 逐字一致（openssl rand -hex 32）
 * @param keyId          密钥槽位名，轮换期间两端日志靠它指认是哪把钥匙
 * @param connectTimeout 建连超时
 * @param readTimeout    读超时：租户端建号要跑一次 BCrypt（约 60ms），留足余量
 */
@ConfigurationProperties(prefix = "platform.app-server")
public record AppServerProperties(Boolean enabled, String baseUrl, String secret, String keyId,
                                 Duration connectTimeout, Duration readTimeout) {
}
