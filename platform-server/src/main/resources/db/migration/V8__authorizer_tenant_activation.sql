-- 小程序列表要显示「管理后台是否已开通」，开通动作在租户应用后端建租户，
-- 这里只记住那一边的主键与标识，以及最近一次失败原因（运营不用翻日志就能看到为什么没开成）。
-- 绝不存管理员口令，连加密也不存：口令只在平台后端 → 租户应用后端那一跳的明文 body 里过一次，
-- 落库的是租户端 BCrypt 之后的结果。
ALTER TABLE wechat_authorizer
    ADD COLUMN tenant_id      BIGINT       NULL COMMENT '应用后端 tenant.id'          AFTER register_type,
    ADD COLUMN tenant_code    VARCHAR(32)  NULL COMMENT '租户标识（X-Tenant-Code）'    AFTER tenant_id,
    ADD COLUMN tenant_status  VARCHAR(16)  NOT NULL DEFAULT 'NONE' COMMENT 'NONE/ACTIVATED/FAILED' AFTER tenant_code,
    ADD COLUMN activated_at   DATETIME     NULL COMMENT '最近一次成功开通时间'          AFTER tenant_status,
    ADD COLUMN activate_error VARCHAR(255) NULL COMMENT '最近一次失败原因（不含口令）'   AFTER activated_at;

-- 列表页按「已开通/未开通/开通失败」筛选
CREATE INDEX idx_authorizer_tenant_status ON wechat_authorizer (tenant_status);
