package com.jistack.platform.module.authorizer;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import lombok.ToString;

import java.time.LocalDateTime;

@Data
@ToString(exclude = "refreshToken")
@TableName("wechat_authorizer")
public class Authorizer {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String componentAppid;
    private String authorizerAppid;
    private String nickName;
    private String headImg;
    private String qrcodeUrl;
    private String alias;
    private String principalName;
    private String originalUsername;
    private Integer verifyType;
    private Integer serviceType;
    /** 小程序注册方式（api_get_authorizer_info）：0 普通方式注册，非 0 才是通过 API 注册。 */
    private Integer registerType;
    /** 以下 5 列是「管理后台开通」在平台侧的投影，真正的租户数据在应用后端库里。 */
    private Long tenantId;
    private String tenantCode;
    /** NONE 未开通 / ACTIVATED 已开通 / FAILED 上次失败。与 auth_state 是两回事，故不叫 status。 */
    private String tenantStatus;
    private LocalDateTime activatedAt;
    private String activateError;
    private String funcInfoJson;
    private String refreshTokenEnc;
    private LocalDateTime tokenExpiredAt;
    private String authState;
    private LocalDateTime authorizedAt;
    private String releaseVersion;
    private String verifyInfo;
    private String remark;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 解密后的 refresh_token，仅在服务内部流转，不参与持久化与序列化。 */
    @TableField(exist = false)
    @JsonIgnore
    private transient String refreshToken;
}
