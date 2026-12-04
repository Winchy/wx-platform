/**
 * 管理员初始口令与用户名建议：激活、重置两个弹窗共用。
 *
 * 口令用 crypto.getRandomValues 而不是 Math.random：后者是可预测的伪随机，
 * 生成出来的口令不该用来保护一个能导出会员名册的后台账号。
 */

/** 排除易混字符（0/O/1/l/I）：口令要被人抄进微信发给协会管理员，读错一次就是一次「登不进去」 */
const ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789#-_'

/** 租户端只限长度 8–64；16 位在这个字母表下约 93 bit 熵 */
export const DEFAULT_PASSWORD_LENGTH = 16

export function generateInitialPassword(length = DEFAULT_PASSWORD_LENGTH): string {
  // 256 不能被字母表长度整除，只取能整除的那段字节，否则尾部字符出现概率偏高
  const fairMax = Math.floor(256 / ALPHABET.length) * ALPHABET.length
  const chars: string[] = []
  while (chars.length < length) {
    const bytes = new Uint8Array(length - chars.length + 8)
    crypto.getRandomValues(bytes)
    for (const byte of bytes) {
      if (byte < fairMax) chars.push(ALPHABET[byte % ALPHABET.length])
      if (chars.length === length) break
    }
  }
  return chars.join('')
}

/**
 * 用户名只是输入框的 placeholder，不会自动提交：默认给 admin 一定撞（演示租户已经占了这个名字），
 * 所以照着微信号起，没有微信号就用 AppID 去掉 wx 的那段。
 */
export function suggestAdminUsername(appid: string, alias?: string | null): string {
  const clean = (value: string): string => value.replace(/[^A-Za-z0-9_.-]/g, '').toLowerCase()
  const seed = clean(alias ?? '') || clean(appid.replace(/^wx/i, ''))
  return `admin-${seed}`.slice(0, 32)
}
