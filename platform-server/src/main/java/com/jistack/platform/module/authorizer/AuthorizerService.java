package com.jistack.platform.module.authorizer;

import com.jistack.platform.common.web.BizException;
import com.jistack.platform.common.web.PageResult;
import com.jistack.platform.module.log.OperationLogService;
import com.jistack.platform.module.system.PlatformConfig;
import com.jistack.platform.module.system.PlatformConfigService;
import com.jistack.platform.wechat.client.MiniProgramApi;
import com.jistack.platform.wechat.client.WechatApiException;
import com.jistack.platform.wechat.service.AuthorizerWriter;
import com.jistack.platform.wechat.service.AuthorizationService;
import com.jistack.platform.wechat.token.AuthorizerTokenService;
import com.jistack.platform.wechat.token.ComponentTokenService;
import com.jistack.platform.wechat.service.WechatCaller;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 已接入小程序（授权方）的查询与维护。列表数据以本地库为准，展示字段在需要时从微信回源刷新。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthorizerService {

    /** 管理后台开通状态。与 auth_state 无关：解除授权不会停用租户。 */
    static final String TENANT_NONE = "NONE";
    static final String TENANT_ACTIVATED = "ACTIVATED";
    static final String TENANT_FAILED = "FAILED";

    private static final String ACTION_ACTIVATE = "tenant.activate";
    private static final String ACTION_RESET_PASSWORD = "tenant.reset_admin_password";

    // 与租户应用后端 PlatformTenantService 同规则：在这里先挡一遍，运营就不用等一个来回才知道写错了
    private static final Pattern APPID = Pattern.compile("^wx[0-9a-zA-Z]{6,32}$");
    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_.-]{3,32}$");
    private static final Pattern CODE = Pattern.compile("^[a-z0-9-]{3,32}$");
    private static final int PASSWORD_MIN = 8;
    private static final int PASSWORD_MAX = 64;
    /** activate_error 的列宽 */
    private static final int ERROR_MAX = 255;

    private final AuthorizerMapper authorizerMapper;
    private final AuthorizerWriter authorizerWriter;
    private final AuthorizationService authorizationService;
    private final AuthorizerTokenService authorizerTokenService;
    private final ComponentTokenService componentTokenService;
    private final PlatformConfigService configService;
    private final WechatCaller caller;
    private final TenantAppClient tenantAppClient;
    private final OperationLogService operationLogService;

    public PageResult<Map<String, Object>> page(String keyword, String authState, String tenantStatus,
                                                long page, long size) {
        LambdaQueryWrapper<Authorizer> wrapper = new LambdaQueryWrapper<Authorizer>()
                .eq(StringUtils.hasText(authState), Authorizer::getAuthState, authState)
                .eq(StringUtils.hasText(tenantStatus), Authorizer::getTenantStatus, tenantStatus)
                .orderByDesc(Authorizer::getId);
        if (StringUtils.hasText(keyword)) {
            String like = keyword.trim();
            wrapper.and(w -> w.like(Authorizer::getNickName, like)
                    .or().like(Authorizer::getAuthorizerAppid, like)
                    .or().like(Authorizer::getPrincipalName, like)
                    .or().like(Authorizer::getAlias, like));
        }
        Page<Authorizer> result = authorizerMapper.selectPage(new Page<>(page, size), wrapper);
        return new PageResult<>(result.getRecords().stream().map(AuthorizerService::toVO).toList(),
                result.getTotal(), page, size);
    }

    /** 详情只读本地记录：取消授权后仍要能看到状态并入口重新授权，409 只保留给开发/发布操作。 */
    public Map<String, Object> detail(String appid) {
        Authorizer authorizer = authorizerWriter.find(appid);
        if (authorizer == null) {
            throw BizException.notFound("小程序 " + appid + " 尚未接入第三方平台，请先完成扫码授权");
        }
        Map<String, Object> vo = toVO(authorizer);
        vo.put("funcScopes", authorizerWriter.describeFuncScopes(authorizer.getFuncInfoJson()));
        vo.put("experienceQrcodeUrl", "/api/authorizers/" + appid + "/experience-qrcode");
        return vo;
    }

    /** 从微信回源刷新昵称/主体/认证状态等展示字段。 */
    public Map<String, Object> refreshFromWechat(String appid) {
        Authorizer authorizer = authorizerWriter.refreshInfo(appid);
        return toVO(authorizer);
    }

    /** 体验版与线上版信息，直接来自 wxa/getversioninfo。 */
    public Map<String, Object> versionInfo(String appid) {
        JsonNode node = caller.authorizer(appid, "getversioninfo", MiniProgramApi::versionInfo);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("expInfo", node.path("exp_info"));
        result.put("releaseInfo", node.path("release_info"));
        return result;
    }

    public Map<String, Object> refreshToken(String appid) {
        JsonNode node = authorizerTokenService.refresh(appid);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("expiresIn", node.path("expires_in").asLong(0));
        result.put("tokenRefreshed", true);
        return result;
    }

    public Map<String, Object> createAuthSession(String bizAppid, List<Integer> funcScopeIds) {
        return authorizationService.createAuthSession(bizAppid, funcScopeIds);
    }

    public Map<String, Object> authSessionStatus(String state) {
        return authorizationService.sessionStatus(state);
    }

    public int syncFromWechat() {
        return authorizationService.syncAuthorizerList();
    }

    public void revoke(String appid) {
        authorizationService.revokeLocal(appid);
        authorizerTokenService.invalidate(appid);
    }

    /**
     * 在协会应用后端开通这个小程序的管理后台：把微信侧的基本信息加上运营填的管理员凭据签个名送过去，
     * 成功就在本地记下对面的租户主键与标识。
     *
     * <p>不加 {@code @Transactional}：这一跳最长要等 15 秒（对端要跑一次 BCrypt），
     * 为了一条 UPDATE 占着数据库连接不值得；两次本地写各自是单条语句，本来就是原子的。
     */
    public Map<String, Object> activate(String appid, String adminUsername, String adminPassword, String code) {
        String normalizedAppid = requireAppid(appid);
        Authorizer authorizer = requireActivated(normalizedAppid);
        if (!"AUTHORIZED".equals(authorizer.getAuthState())) {
            throw new BizException(400, "小程序 " + normalizedAppid + " 当前授权状态为 "
                    + authorizer.getAuthState() + "，请先完成扫码授权再开通管理后台");
        }
        String name = displayName(authorizer);
        String username = requireUsername(adminUsername);
        String password = requirePassword(adminPassword, "初始密码");
        String tenantCode = requireCode(code);

        // adminNickname / logoText / slogan 平台侧没有来源，留空由租户端按自己的默认值补
        var command = new TenantAppClient.ActivateCommand(normalizedAppid, name, tenantCode, username, password,
                null, authorizer.getAlias(), null, authorizer.getHeadImg(), null);
        long start = System.currentTimeMillis();
        TenantAppClient.TenantActivation result;
        try {
            result = tenantAppClient.activate(command);
        } catch (AppServerException ex) {
            String reason = failureReason(ex);
            markFailed(authorizer, reason);
            operationLogService.record(ACTION_ACTIVATE, normalizedAppid, TenantAppClient.ACTIVATE_PATH,
                    requestSummary(username, tenantCode), null, false, ex.getRemoteCode(), reason, cost(start));
            throw mapRemote(ex);
        }
        markActivated(authorizer, result);
        operationLogService.record(ACTION_ACTIVATE, normalizedAppid, TenantAppClient.ACTIVATE_PATH,
                requestSummary(username, tenantCode),
                "tenantCode=" + result.tenantCode() + " alreadyActivated=" + result.alreadyActivated()
                        + " adminCreated=" + result.adminCreated(),
                true, 0, null, cost(start));

        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("tenantStatus", TENANT_ACTIVATED);
        vo.put("tenantId", result.tenantId());
        vo.put("tenantCode", result.tenantCode());
        vo.put("tenantName", result.tenantName());
        // 用户名以租户端返回的为准：命中「此前已开通」时它会回给我们已经存在的那个账号
        vo.put("adminUsername", result.adminUsername());
        vo.put("adminRole", result.adminRole());
        vo.put("alreadyActivated", result.alreadyActivated());
        vo.put("adminCreated", result.adminCreated());
        vo.put("adminLoginUrl", result.adminLoginUrl());
        vo.put("activatedAt", authorizer.getActivatedAt());
        // 这里不返回初始密码：它只活在弹窗自己的输入框里，抄过就没了
        return vo;
    }

    /**
     * 重置这个小程序管理后台的口令。运营没复制初始密码就把弹窗关掉时，这是唯一的补救入口。
     *
     * <p>失败时不改 {@code tenant_status}：租户本来就是开通着的，把它刷成 FAILED 会让列表建议
     * 运营再点一次「激活」，那才是真正的风险。
     */
    public Map<String, Object> resetAdminPassword(String appid, String adminUsername, String newPassword) {
        String normalizedAppid = requireAppid(appid);
        Authorizer authorizer = requireActivated(normalizedAppid);
        if (!TENANT_ACTIVATED.equals(authorizer.getTenantStatus())) {
            throw new BizException(400, "小程序 " + normalizedAppid + " 还没有开通管理后台，请先在列表里点「激活」");
        }
        String password = requirePassword(newPassword, "新密码");
        String username = StringUtils.hasText(adminUsername) ? requireUsername(adminUsername) : null;

        long start = System.currentTimeMillis();
        TenantAppClient.AdminPasswordReset result;
        try {
            result = tenantAppClient.resetAdminPassword(normalizedAppid, password, username);
        } catch (AppServerException ex) {
            String reason = failureReason(ex);
            operationLogService.record(ACTION_RESET_PASSWORD, normalizedAppid,
                    TenantAppClient.adminPasswordPath(normalizedAppid), requestSummary(username, null),
                    null, false, ex.getRemoteCode(), reason, cost(start));
            throw mapRemote(ex);
        }
        operationLogService.record(ACTION_RESET_PASSWORD, normalizedAppid,
                TenantAppClient.adminPasswordPath(normalizedAppid), requestSummary(username, null),
                "tenantCode=" + result.tenantCode(), true, 0, null, cost(start));

        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("tenantId", result.tenantId());
        vo.put("tenantCode", result.tenantCode());
        vo.put("adminUsername", result.adminUsername());
        vo.put("passwordChanged", true);
        vo.put("activatedAt", authorizer.getActivatedAt());
        return vo;
    }

    private Authorizer requireActivated(String appid) {
        Authorizer authorizer = authorizerWriter.find(appid);
        if (authorizer == null) {
            throw BizException.notFound("小程序 " + appid + " 尚未接入第三方平台，请先完成扫码授权");
        }
        return authorizer;
    }

    /** 名称以微信回源为准；还没刷新过资料时开通出来的租户会叫一个没意义的名字，所以宁可直接拦下。 */
    private static String displayName(Authorizer authorizer) {
        if (StringUtils.hasText(authorizer.getNickName())) {
            return authorizer.getNickName().trim();
        }
        if (StringUtils.hasText(authorizer.getPrincipalName())) {
            return authorizer.getPrincipalName().trim();
        }
        throw new BizException(400, "还没有取到这个小程序名称，请先点「刷新信息」再开通管理后台");
    }

    private static String requireAppid(String appid) {
        String value = appid == null ? "" : appid.trim();
        if (!APPID.matcher(value).matches()) {
            // 这个值会拼进请求 path，而 path 又参与签名：放一个带斜杠或问号的进来，签名与实发地址就对不上了
            throw new BizException(400, "AppID 格式不正确：" + previewValue(appid));
        }
        return value;
    }

    private static String requireUsername(String adminUsername) {
        String value = adminUsername == null ? "" : adminUsername.trim();
        if (!USERNAME.matcher(value).matches()) {
            throw new BizException(400, "管理员用户名需为 3–32 位字母、数字、下划线、点或中划线");
        }
        return value;
    }

    private static String requirePassword(String password, String label) {
        String value = password == null ? "" : password;
        if (value.length() < PASSWORD_MIN || value.length() > PASSWORD_MAX) {
            throw new BizException(400, label + "长度需在 " + PASSWORD_MIN + "–" + PASSWORD_MAX + " 位之间");
        }
        return value;
    }

    /** 空串按「不传」处理，与租户端一致。 */
    private static String requireCode(String code) {
        String value = code == null ? "" : code.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (!CODE.matcher(value).matches()) {
            throw new BizException(400, "租户标识需为 3–32 位小写字母、数字或中划线");
        }
        return value;
    }

    /**
     * 只更新 V8 那 5 列，不做整行读改写：这一行的 nick_name / head_img 会被「刷新信息」并发写，
     * 而且 {@code updateById} 默认 NOT_NULL 策略根本清不掉 activate_error。
     */
    private void markActivated(Authorizer authorizer, TenantAppClient.TenantActivation result) {
        LocalDateTime now = LocalDateTime.now();
        authorizerMapper.update(null, new LambdaUpdateWrapper<Authorizer>()
                .eq(Authorizer::getId, authorizer.getId())
                .set(Authorizer::getTenantId, result.tenantId())
                .set(Authorizer::getTenantCode, result.tenantCode())
                .set(Authorizer::getTenantStatus, TENANT_ACTIVATED)
                .set(Authorizer::getActivatedAt, now)
                .set(Authorizer::getActivateError, null));
        authorizer.setTenantId(result.tenantId());
        authorizer.setTenantCode(result.tenantCode());
        authorizer.setTenantStatus(TENANT_ACTIVATED);
        authorizer.setActivatedAt(now);
        authorizer.setActivateError(null);
    }

    private void markFailed(Authorizer authorizer, String reason) {
        authorizerMapper.update(null, new LambdaUpdateWrapper<Authorizer>()
                .eq(Authorizer::getId, authorizer.getId())
                .set(Authorizer::getTenantStatus, TENANT_FAILED)
                .set(Authorizer::getActivateError, reason));
        authorizer.setTenantStatus(TENANT_FAILED);
        authorizer.setActivateError(reason);
    }

    /**
     * 远端错误码到本站错误码的再映射，两条硬约束：
     * <ul>
     *   <li><b>绝不外抛 401</b>：{@code platform-web/src/utils/request.ts} 见 HTTP 401 就清 token 跳登录，
     *       对端密钥配错会把运营人员从自己的会话里踢出去，看起来像「平台把我登出了」。</li>
     *   <li>400/409 原样保留，弹窗要按 code 区分是「用户名重了」还是「参数写错了」。</li>
     * </ul>
     */
    private static BizException mapRemote(AppServerException ex) {
        String message = ex.getMessage();
        return switch (ex.getRemoteCode()) {
            case 401, 403 -> new BizException(502,
                    "协会应用后端不接受平台签名（多半是 PLATFORM_APP_SERVER_SECRET 与对方 app.platform.secret 不一致，"
                            + "或两台服务器时钟相差超过 5 分钟）：" + message);
            case 400 -> new BizException(400, message);
            case 404 -> new BizException(404, message);
            case 409 -> new BizException(409, message);
            default -> new BizException(502, "协会应用后端返回：" + message);
        };
    }

    /** 落 activate_error 的一句话原因，带远端码便于只看列表页的人定位；口令不会出现在里面。 */
    private static String failureReason(AppServerException ex) {
        String reason = "[" + ex.getRemoteCode() + "] " + (ex.getMessage() == null ? "未知错误" : ex.getMessage());
        return reason.length() <= ERROR_MAX ? reason : reason.substring(0, ERROR_MAX);
    }

    /**
     * 审计摘要手工拼，绝不 {@code writeValueAsString(payload)}：那个 payload 里有管理员初始明文口令，
     * 而 {@code wechat_operation_log} 只做长度截断、不脱敏。
     */
    private static String requestSummary(String adminUsername, String code) {
        StringBuilder summary = new StringBuilder(64);
        if (adminUsername != null) {
            summary.append("adminUsername=").append(adminUsername);
        }
        if (code != null) {
            summary.append(summary.length() == 0 ? "" : " ").append("code=").append(code);
        }
        return summary.length() == 0 ? null : summary.toString();
    }

    private static int cost(long startMillis) {
        return (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - startMillis);
    }

    private static String previewValue(String value) {
        if (!StringUtils.hasText(value)) {
            return "<空>";
        }
        String flat = value.replaceAll("\\s+", " ").trim();
        return flat.length() <= 40 ? flat : flat.substring(0, 40) + "…";
    }

    /** 概览页健康信息。 */
    public Map<String, Object> health() {
        PlatformConfig config = configService.load();
        boolean ready = configService.isReady(config);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("configReady", ready && config.getStatus() != null && config.getStatus() == 1);
        result.put("authorizerTotal", authorizerMapper.selectCount(null));
        result.put("authorizedCount", authorizerMapper.selectCount(new LambdaQueryWrapper<Authorizer>()
                .eq(Authorizer::getAuthState, "AUTHORIZED")));
        result.put("ticketAgeSeconds", config.getComponentAppid() == null ? -1
                : componentTokenService.ticketAgeSeconds(config.getComponentAppid()));
        result.put("ticketFresh", config.getComponentAppid() != null
                && componentTokenService.ticketFresh(config.getComponentAppid()));
        result.put("componentTokenValid", componentTokenService.nextExpiry() != null);
        result.put("tokenExpiresAt", componentTokenService.nextExpiry());
        if (ready && StringUtils.hasText(config.getComponentAppid())) {
            try {
                componentTokenService.get();
                result.put("componentTokenCheck", "ok");
            } catch (RuntimeException ex) {
                result.put("componentTokenCheck", ex.getMessage());
            }
        }
        return result;
    }

    /** 校验连通性：真正取一次 component_access_token，并把微信错误原样返回。 */
    public Map<String, Object> checkConnectivity() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            String token = componentTokenService.forceRefresh();
            result.put("ok", true);
            result.put("expiresIn", 7200);
            result.put("ticketAgeSeconds", ticketAge());
            log.info("component_access_token 获取成功，长度={}", token.length());
        } catch (WechatApiException ex) {
            result.put("ok", false);
            result.put("errcode", ex.getErrcode());
            result.put("errmsg", ex.getErrmsg());
        } catch (RuntimeException ex) {
            result.put("ok", false);
            result.put("errcode", -1);
            result.put("errmsg", ex.getMessage());
        }
        return result;
    }

    /** ticket 长时间没推送时可主动请求微信重新开始推送（该接口凭据在 body，不需要 component token）。 */
    public Map<String, Object> restartTicketPush() {
        PlatformConfig config = configService.requireReady();
        JsonNode node = caller.platform("api_start_push_ticket",
                api -> com.jistack.platform.wechat.client.ComponentApi
                        .startPushTicket(api, config.getComponentAppid(), config.getComponentSecret()));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("errcode", node.path("errcode").asInt(0));
        result.put("errmsg", node.path("errmsg").asText("ok"));
        result.put("ticketAgeSeconds", ticketAge());
        return result;
    }

    private long ticketAge() {
        PlatformConfig config = configService.load();
        return config.getComponentAppid() == null ? -1
                : componentTokenService.ticketAgeSeconds(config.getComponentAppid());
    }

    public static Map<String, Object> toVO(Authorizer entity) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("appid", entity.getAuthorizerAppid());
        vo.put("nickName", entity.getNickName());
        vo.put("headImg", entity.getHeadImg());
        vo.put("alias", entity.getAlias());
        vo.put("principalName", entity.getPrincipalName());
        vo.put("originalUsername", entity.getOriginalUsername());
        vo.put("verifyType", entity.getVerifyType());
        vo.put("serviceType", entity.getServiceType());
        vo.put("authState", entity.getAuthState());
        vo.put("authorizedAt", entity.getAuthorizedAt());
        vo.put("tokenExpiredAt", entity.getTokenExpiredAt());
        vo.put("releaseVersion", entity.getReleaseVersion());
        vo.put("remark", entity.getRemark());
        vo.put("tenantStatus", StringUtils.hasText(entity.getTenantStatus())
                ? entity.getTenantStatus() : TENANT_NONE);
        vo.put("tenantId", entity.getTenantId());
        vo.put("tenantCode", entity.getTenantCode());
        vo.put("activatedAt", entity.getActivatedAt());
        vo.put("activateError", entity.getActivateError());
        return vo;
    }
}
