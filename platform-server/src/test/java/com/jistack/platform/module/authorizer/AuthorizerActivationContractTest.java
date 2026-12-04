package com.jistack.platform.module.authorizer;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jistack.platform.common.web.BizException;
import com.jistack.platform.common.web.GlobalExceptionHandler;
import com.jistack.platform.module.log.OperationLogService;
import com.jistack.platform.module.system.PlatformConfigService;
import com.jistack.platform.wechat.service.AuthorizationService;
import com.jistack.platform.wechat.service.AuthorizerWriter;
import com.jistack.platform.wechat.service.WechatCaller;
import com.jistack.platform.wechat.token.AuthorizerTokenService;
import com.jistack.platform.wechat.token.ComponentTokenService;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 「激活管理后台」在平台侧的行为：请求体绑定、远端错误码再映射（关键是不能有 401 出去）、
 * 本地只回写 V8 那 5 列、以及审计摘要里不含口令。
 *
 * <p>用 standalone MockMvc + mock 依赖，不连 MySQL/Redis，也不真的发 HTTP
 *（那一跳的线上形状由 {@link TenantAppClientContractTest} 用 MockWebServer 覆盖）。
 */
class AuthorizerActivationContractTest {

    static {
        // Wrapper 靠实体列缓存把 Authorizer::getTenantStatus 翻成 tenant_status，那份缓存平时由容器扫描实体时建好；
        // 纯单测没有容器，不先初始化就会在回写那一步当场抛 can not find lambda cache
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Authorizer.class);
    }

    private static final String APPID = "wxd44e7092930e477c";
    private static final String PASSWORD = "Init-2026-pass";
    private static final String TENANT_CODE = "mpd44e7092930e477c";

    private final ObjectMapper json = new ObjectMapper();
    private AuthorizerMapper authorizerMapper;
    private TenantAppClient tenantAppClient;
    private OperationLogService operationLogService;
    private AuthorizerService service;
    private MockMvc mvc;

    private final Authorizer authorizer = authorized();

    private static Authorizer authorized() {
        Authorizer entity = new Authorizer();
        entity.setId(9L);
        entity.setAuthorizerAppid(APPID);
        entity.setNickName("示例市智能制造行业协会");
        entity.setAlias("smart-mfg");
        entity.setHeadImg("https://thirdwx.qlogo.cn/mmopen/vi_32/x/132");
        entity.setAuthState("AUTHORIZED");
        entity.setTenantStatus("NONE");
        return entity;
    }

    @BeforeEach
    void setUp() {
        authorizerMapper = mock(AuthorizerMapper.class);
        tenantAppClient = mock(TenantAppClient.class);
        operationLogService = mock(OperationLogService.class);
        AuthorizerWriter authorizerWriter = mock(AuthorizerWriter.class);
        when(authorizerWriter.find(APPID)).thenReturn(authorizer);
        service = new AuthorizerService(authorizerMapper, authorizerWriter,
                mock(AuthorizationService.class), mock(AuthorizerTokenService.class),
                mock(ComponentTokenService.class), mock(PlatformConfigService.class),
                mock(WechatCaller.class), tenantAppClient, operationLogService);
        mvc = MockMvcBuilders.standaloneSetup(new AuthorizerController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private void activationSucceeded() {
        when(tenantAppClient.activate(any())).thenReturn(new TenantAppClient.TenantActivation(
                4L, TENANT_CODE, "示例市智能制造行业协会", "admin-smia", "ADMIN", false, true,
                "https://admin.example.com/login"));
    }

    private void activationFails(int remoteCode, String message) {
        // doThrow 而不是 when().thenThrow()：同一实例上重复打桩会在打桩阶段就把上一个桩的异常抛出来
        doThrow(new AppServerException(remoteCode, message)).when(tenantAppClient).activate(any());
    }

    /** 界面按信封 code 分支，HTTP 状态只用来判断会不会被 request.ts 当成登录过期。 */
    private static ResultMatcher noPasswordInBody() {
        return result -> assertThat(result.getResponse().getContentAsString())
                .as("响应里绝不能回显管理员初始口令")
                .doesNotContain(PASSWORD);
    }

    @Test
    @DisplayName("激活：请求体绑定成功，响应有租户标识与后台链接，没有口令")
    void activateBindsBodyAndReturnsEnvelope() throws Exception {
        activationSucceeded();

        mvc.perform(post("/api/authorizers/" + APPID + "/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(new AuthorizerController.ActivateRequest(
                                "admin-smia", PASSWORD, null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.tenantStatus").value("ACTIVATED"))
                .andExpect(jsonPath("$.data.tenantCode").value(TENANT_CODE))
                .andExpect(jsonPath("$.data.adminUsername").value("admin-smia"))
                .andExpect(jsonPath("$.data.alreadyActivated").value(false))
                .andExpect(jsonPath("$.data.adminLoginUrl").value("https://admin.example.com/login"))
                .andExpect(noPasswordInBody());

        ArgumentCaptor<TenantAppClient.ActivateCommand> command =
                ArgumentCaptor.forClass(TenantAppClient.ActivateCommand.class);
        verify(tenantAppClient).activate(command.capture());
        assertThat(command.getValue().appid()).isEqualTo(APPID);
        assertThat(command.getValue().name()).isEqualTo("示例市智能制造行业协会");
        assertThat(command.getValue().adminPassword()).isEqualTo(PASSWORD);
        assertThat(command.getValue().code()).isNull();
        // 「把基本信息带过去」：微信号当简称、头像原样带过去，协会可在后台改
        assertThat(command.getValue().shortName()).isEqualTo("smart-mfg");
        assertThat(command.getValue().logoUrl()).contains("thirdwx.qlogo.cn");
    }

    @Test
    @DisplayName("激活成功：SET 子句只有 V8 那 5 列，activate_error 显式清成 NULL")
    @SuppressWarnings("unchecked")
    void activationWritesOnlyTenantColumns() {
        activationSucceeded();

        service.activate(APPID, "admin-smia", PASSWORD, null);

        ArgumentCaptor<LambdaUpdateWrapper<Authorizer>> captor =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(authorizerMapper).update(isNull(), captor.capture());
        LambdaUpdateWrapper<Authorizer> wrapper = captor.getValue();
        String sqlSet = wrapper.getSqlSet();
        assertThat(sqlSet).contains("tenant_status", "tenant_id", "tenant_code", "activated_at", "activate_error");
        assertThat(sqlSet).as("别把 nick_name / refresh_token 之类的列一起写掉")
                .doesNotContain("nick_name").doesNotContain("head_img").doesNotContain("refresh_token");
        // 清列靠的是「绑值为 NULL 的显式 SET」，updateById 的 NOT_NULL 策略做不到
        String errorPlaceholder = placeholderOf(sqlSet, "activate_error");
        assertThat(wrapper.getParamNameValuePairs()).containsEntry(errorPlaceholder, null);

        assertThat(authorizer.getTenantStatus()).isEqualTo("ACTIVATED");
        assertThat(authorizer.getTenantCode()).isEqualTo(TENANT_CODE);
        assertThat(authorizer.getActivateError()).isNull();
        verify(authorizerMapper, never()).updateById(any(Authorizer.class));
    }

    @Test
    @DisplayName("审计摘要只有用户名与租户标识，没有口令")
    void auditSummaryIsRedacted() {
        activationSucceeded();

        service.activate(APPID, "admin-smia", PASSWORD, "smart-mfg");

        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        verify(operationLogService).record(eq("tenant.activate"), eq(APPID),
                eq(TenantAppClient.ACTIVATE_PATH), summary.capture(), anyString(), eq(true),
                eq(0), isNull(), anyInt());
        assertThat(summary.getValue())
                .contains("adminUsername=admin-smia").contains("code=smart-mfg")
                .doesNotContain(PASSWORD);
    }

    @Test
    @DisplayName("远端 401 出去必须是 502：HTTP 401 会把运营从自己的登录态里踢出去")
    void signatureRejectionNeverLeavesAsHttp401() throws Exception {
        activationFails(401, "签名校验失败");

        mvc.perform(post("/api/authorizers/" + APPID + "/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adminUsername\":\"admin-smia\",\"adminPassword\":\"" + PASSWORD + "\"}"))
                // 本站 GlobalExceptionHandler 把非 401/403/404 的业务码统一落在 HTTP 400 上
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(502))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不接受平台签名")))
                .andExpect(noPasswordInBody());

        assertThat(authorizer.getTenantStatus()).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("远端 403（对面没配密钥）也归到签名问题，而不是权限问题")
    void unconfiguredRemoteSecretReadsAsSignatureProblem() {
        activationFails(403, "服务端未配置平台签名密钥（app.platform.secret）");

        assertThatThrownBy(() -> service.activate(APPID, "admin-smia", PASSWORD, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不接受平台签名")
                .extracting("code").isEqualTo(502);
    }

    @Test
    @DisplayName("远端 409 原样保留 code，界面才能区分「用户名重了」与别的错误")
    void remoteConflictKeepsItsCode() throws Exception {
        activationFails(409, "该用户名已存在");

        mvc.perform(post("/api/authorizers/" + APPID + "/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adminUsername\":\"admin\",\"adminPassword\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("该用户名已存在"));

        // 失败原因落进 activate_error，列表页的 tooltip 直接能看到
        assertThat(authorizer.getActivateError()).isEqualTo("[409] 该用户名已存在");
    }

    @Test
    @DisplayName("失败原因过长要截到列宽，否则回写状态这一步自己就先报错")
    void longFailureReasonIsTruncatedToColumnWidth() {
        activationFails(500, "x".repeat(600));

        assertThatThrownBy(() -> service.activate(APPID, "admin-smia", PASSWORD, null))
                .isInstanceOf(BizException.class);

        assertThat(authorizer.getActivateError()).hasSize(255);
    }

    @Test
    @DisplayName("还没刷新过资料（名称为空）时不开通，一个请求都不发")
    void missingNameFailsBeforeAnyHttpCall() {
        authorizer.setNickName(null);
        authorizer.setPrincipalName(null);

        assertThatThrownBy(() -> service.activate(APPID, "admin-smia", PASSWORD, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("刷新信息");

        verify(tenantAppClient, never()).activate(any());
        verify(authorizerMapper, never()).update(isNull(), any());
    }

    @Test
    @DisplayName("用户名/口令/租户标识/AppID 在本地先校验，省一个来回")
    void badCredentialsFailLocally() {
        assertThatThrownBy(() -> service.activate(APPID, "a", PASSWORD, null))
                .isInstanceOf(BizException.class).hasMessageContaining("管理员用户名");
        assertThatThrownBy(() -> service.activate(APPID, "admin-smia", "short1", null))
                .isInstanceOf(BizException.class).hasMessageContaining("初始密码");
        assertThatThrownBy(() -> service.activate(APPID, "admin-smia", PASSWORD, "UPPER"))
                .isInstanceOf(BizException.class).hasMessageContaining("租户标识");
        assertThatThrownBy(() -> service.activate("not-an-appid", "admin-smia", PASSWORD, null))
                .isInstanceOf(BizException.class).hasMessageContaining("AppID");
        // 带斜杠的 appid 会改变请求 path，而 path 参与签名，绝不能放行
        assertThatThrownBy(() -> service.activate(APPID + "/../admin", "admin-smia", PASSWORD, null))
                .isInstanceOf(BizException.class).hasMessageContaining("AppID");

        verify(tenantAppClient, never()).activate(any());
    }

    @Test
    @DisplayName("未授权的小程序不开通：基本信息都还没回源")
    void unauthorizedAuthorizerFailsBeforeAnyHttpCall() {
        authorizer.setAuthState("UNAUTHORIZED");

        assertThatThrownBy(() -> service.activate(APPID, "admin-smia", PASSWORD, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("扫码授权");

        verify(tenantAppClient, never()).activate(any());
    }

    @Test
    @DisplayName("重置口令：没开通过时先给出「去点激活」，不发消息")
    void resetRequiresActivatedTenant() {
        assertThatThrownBy(() -> service.resetAdminPassword(APPID, null, "Rotated-2026-pass"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("激活");

        verify(tenantAppClient, never()).resetAdminPassword(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("重置失败绝不把已开通的租户刷成「开通失败」")
    void resetFailureDoesNotDowngradeTenantStatus() {
        authorizer.setTenantStatus("ACTIVATED");
        authorizer.setTenantCode(TENANT_CODE);
        doThrow(new AppServerException(500, "服务器内部错误"))
                .when(tenantAppClient).resetAdminPassword(eq(APPID), eq("Rotated-2026-pass"), isNull());

        assertThatThrownBy(() -> service.resetAdminPassword(APPID, null, "Rotated-2026-pass"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("服务器内部错误");

        assertThat(authorizer.getTenantStatus()).isEqualTo("ACTIVATED");
        verify(authorizerMapper, never()).update(isNull(), any());
        verify(operationLogService).record(eq("tenant.reset_admin_password"), eq(APPID),
                eq(TenantAppClient.adminPasswordPath(APPID)), any(), isNull(), eq(false),
                eq(500), anyString(), anyInt());
    }

    @Test
    @DisplayName("重置成功：口令不回显，界面只需要知道是哪个账号")
    void resetReturnsAccountWithoutPassword() throws Exception {
        authorizer.setTenantStatus("ACTIVATED");
        when(tenantAppClient.resetAdminPassword(eq(APPID), eq("Rotated-2026-pass"), eq("admin-smia")))
                .thenReturn(new TenantAppClient.AdminPasswordReset(4L, TENANT_CODE, "admin-smia"));

        mvc.perform(post("/api/authorizers/" + APPID + "/admin-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adminUsername\":\"admin-smia\",\"adminPassword\":\"Rotated-2026-pass\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.adminUsername").value("admin-smia"))
                .andExpect(jsonPath("$.data.passwordChanged").value(true))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain("Rotated-2026-pass"));
    }

    @Test
    @DisplayName("请求体 record 的默认 toString 会打出口令，所以必须覆写")
    void requestRecordsRedactPasswordInToString() {
        assertThat(new AuthorizerController.ActivateRequest("admin-smia", PASSWORD, "code-1").toString())
                .doesNotContain(PASSWORD).contains("admin-smia");
        assertThat(new AuthorizerController.ResetPasswordRequest("admin-smia", PASSWORD).toString())
                .doesNotContain(PASSWORD).contains("admin-smia");
    }

    @Test
    @DisplayName("列表按 tenantStatus 过滤：参数真的进了查询条件")
    @SuppressWarnings("unchecked")
    void pageTakesTenantStatusFilter() {
        doReturn(new Page<Authorizer>(1, 20).setRecords(List.of(authorizer)))
                .when(authorizerMapper).selectPage(any(), any());

        service.page("协会", null, "ACTIVATED", 1, 20);

        ArgumentCaptor<LambdaQueryWrapper<Authorizer>> captor =
                ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(authorizerMapper).selectPage(any(), captor.capture());
        assertThat(captor.getValue().getSqlSegment()).contains("tenant_status");
        assertThat(captor.getValue().getParamNameValuePairs()).containsValue("ACTIVATED");
    }

    @Test
    @DisplayName("不传 tenantStatus 就不加这个条件")
    @SuppressWarnings("unchecked")
    void pageWithoutTenantStatusFilterOmitsTheCondition() {
        doReturn(new Page<Authorizer>(1, 20).setRecords(List.of(authorizer)))
                .when(authorizerMapper).selectPage(any(), any());

        service.page(null, null, null, 1, 20);

        ArgumentCaptor<LambdaQueryWrapper<Authorizer>> captor =
                ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(authorizerMapper).selectPage(any(), captor.capture());
        assertThat(captor.getValue().getSqlSegment()).doesNotContain("tenant_status");
    }

    @Test
    @DisplayName("VO 带出界面要渲染的 4 个字段；老数据 tenant_status 为空按 NONE 输出")
    void toVoCarriesTenantColumns() {
        activationSucceeded();
        service.activate(APPID, "admin-smia", PASSWORD, null);

        var vo = AuthorizerService.toVO(authorizer);
        assertThat(vo).containsEntry("tenantStatus", "ACTIVATED")
                .containsEntry("tenantCode", TENANT_CODE)
                .containsEntry("tenantId", 4L)
                .containsEntry("activateError", null);
        assertThat(vo).containsKey("activatedAt");

        authorizer.setTenantStatus(null);
        assertThat(AuthorizerService.toVO(authorizer)).containsEntry("tenantStatus", "NONE");
    }

    /** 从 SET 子句里取出某一列的占位符名，再回查它绑的实际值。 */
    private static String placeholderOf(String sqlSet, String column) {
        int from = sqlSet.indexOf(column + "=");
        int start = sqlSet.indexOf("MPGENVAL", from);
        int end = sqlSet.indexOf('}', start);
        return sqlSet.substring(start, end);
    }
}
