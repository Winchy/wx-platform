package com.jistack.platform.module.authorizer;

/**
 * 调用租户应用后端失败。
 *
 * <p>{@code remoteCode} 是对方信封里的原始 code（连不上/不是 JSON 时为 {@link #NO_RESPONSE}），
 * 交给 AuthorizerService 决定对外映射——绝不能原样抛出：租户端的 401 是「平台签名不被接受」，
 * 而 platform-web 见 401 会清掉运营自己的登录态并跳登录页。
 */
public class AppServerException extends RuntimeException {

    public static final int NO_RESPONSE = -1;

    private final int remoteCode;

    public AppServerException(int remoteCode, String message) {
        super(message);
        this.remoteCode = remoteCode;
    }

    public AppServerException(int remoteCode, String message, Throwable cause) {
        super(message, cause);
        this.remoteCode = remoteCode;
    }

    public static AppServerException noResponse(String message, Throwable cause) {
        return new AppServerException(NO_RESPONSE, message, cause);
    }

    public static AppServerException noResponse(String message) {
        return new AppServerException(NO_RESPONSE, message);
    }

    public int getRemoteCode() {
        return remoteCode;
    }
}
