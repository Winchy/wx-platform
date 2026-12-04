import type { PageResult } from '@/api/types'
import { del, get, post, type AxiosRequestConfig } from '@/utils/request'

export interface AuthorizerItem {
  appid: string
  nickName: string | null
  headImg: string | null
  alias: string | null
  principalName: string | null
  originalUsername: string | null
  verifyType: number | string | null
  serviceType: number | string | null
  authState: string | null
  authorizedAt: string | number | null
  releaseVersion: string | null
  remark: string | null
  tokenExpiredAt: string | number | null
  /** 管理后台开通状态：NONE 未开通 / ACTIVATED 已开通 / FAILED 上次开通失败 */
  tenantStatus: string | null
  tenantId: number | null
  tenantCode: string | null
  activatedAt: string | number | null
  activateError: string | null
}

/** 详情接口在列表字段之外额外返回权限集与体验版二维码路径 */
export interface AuthorizerDetail extends AuthorizerItem {
  funcScopes: string | null
  experienceQrcodeUrl: string | null
}

export interface AuthorizerQueryParams {
  keyword?: string
  authState?: string
  tenantStatus?: string
  page?: number
  size?: number
}

export type AuthorizerPage = PageResult<AuthorizerItem>

export interface AuthSessionCreateParams {
  /** 可空：不传时由后端生成通用授权链接 */
  bizAppid?: string
  /** 可空：指定后微信只让管理员授权这几项权限集 */
  funcScopeIds?: Array<number | string>
}

export interface AuthSessionCreated {
  state: string
  authUrl: string
  mobileAuthUrl: string | null
  expiresAt: string | number | null
  redirectUri: string | null
}

export type AuthSessionStatus = 'WAITING' | 'CONFIRMED' | 'EXPIRED' | 'FAILED'

export interface AuthSessionResult {
  state: string
  status: AuthSessionStatus
  resultAppid: string | null
  errorMessage: string | null
}

export interface RefreshTokenResult {
  expiresIn: number
  tokenRefreshed: boolean
}

/** 体验版/线上版信息（wxa/getversioninfo 原样透传） */
export interface AuthorizerVersionInfo {
  expInfo: Record<string, unknown> | null
  releaseInfo: Record<string, unknown> | null
}

export function listAuthorizers(
  params: AuthorizerQueryParams,
  config?: AxiosRequestConfig
): Promise<AuthorizerPage> {
  return get<AuthorizerPage>('/authorizers', { ...params }, config)
}

/** 下拉选择用的简版拉取 */
export function fetchAuthorizerOptions(size = 200): Promise<AuthorizerPage> {
  return get<AuthorizerPage>('/authorizers', { page: 1, size })
}

export function getAuthorizer(appid: string): Promise<AuthorizerDetail> {
  return get<AuthorizerDetail>(`/authorizers/${appid}`)
}

export function createAuthSession(params: AuthSessionCreateParams = {}): Promise<AuthSessionCreated> {
  return post<AuthSessionCreated>('/authorizers/auth-sessions', {
    bizAppid: params.bizAppid || undefined,
    funcScopeIds: params.funcScopeIds?.length ? params.funcScopeIds : undefined
  })
}

export function getAuthSession(state: string): Promise<AuthSessionResult> {
  return get<AuthSessionResult>(`/authorizers/auth-sessions/${state}`, undefined, { silent: true })
}

export function refreshAuthorizerInfo(appid: string): Promise<AuthorizerItem> {
  return post<AuthorizerItem>(`/authorizers/${appid}/refresh`)
}

export function getAuthorizerVersion(appid: string): Promise<AuthorizerVersionInfo> {
  return get<AuthorizerVersionInfo>(`/authorizers/${appid}/version`)
}

export function refreshAuthorizerToken(appid: string): Promise<RefreshTokenResult> {
  return post<RefreshTokenResult>(`/authorizers/${appid}/token/refresh`)
}

export function revokeAuthorizer(appid: string): Promise<null> {
  return del<null>(`/authorizers/${appid}`)
}

/** 以微信侧授权关系为准，补录本地缺失的小程序，返回补录条数 */
export function syncAuthorizers(): Promise<number> {
  return post<number>('/authorizers/sync')
}

export interface ActivateTenantParams {
  adminUsername: string
  /** 只在这一跳的明文 body 里出现：平台后端不存、不回显、不写日志 */
  adminPassword: string
  /** 可空：不传时由协会应用后端按 AppID 推导 */
  code?: string
}

export interface TenantActivationResult {
  tenantStatus: string
  tenantId: number | null
  tenantCode: string | null
  tenantName: string | null
  adminUsername: string | null
  adminRole: string | null
  /** 该小程序此前已有租户行：本次不会新建租户，也不会改动任何品牌字段 */
  alreadyActivated: boolean
  /** 本次是否真的建了管理员。**初始口令只在它为 true 时有效**——
   * 「已有租户行但没有管理员」时 alreadyActivated 也是 true，而这次传来的口令就是生效的那份 */
  adminCreated: boolean | null
  /** 协会应用后端配了后台地址才有值 */
  adminLoginUrl?: string | null
  activatedAt: string | number | null
}

export interface AdminPasswordResetResult {
  tenantId: number | null
  tenantCode: string | null
  adminUsername: string | null
  passwordChanged: boolean
  activatedAt: string | number | null
}

/** 在协会应用后端开通这个小程序的管理后台，并建出第一个管理员账号 */
export function activateAuthorizer(
  appid: string,
  params: ActivateTenantParams
): Promise<TenantActivationResult> {
  // silent：错误要在弹窗里内联显示；409「用户名已存在」弹全局 toast 会让人以为是自己登录出了问题
  return post<TenantActivationResult>(`/authorizers/${appid}/activate`, params, { silent: true })
}

/** 重置管理后台口令：运营没抄下初始密码时的唯一补救入口 */
export function resetTenantAdminPassword(
  appid: string,
  params: { adminPassword: string; adminUsername?: string }
): Promise<AdminPasswordResetResult> {
  return post<AdminPasswordResetResult>(`/authorizers/${appid}/admin-password`, params, { silent: true })
}
