<script lang="ts">
export default { name: 'ActivateTenantDialog' }
</script>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { CopyDocument, Refresh } from '@element-plus/icons-vue'

import {
  activateAuthorizer,
  type ActivateTenantParams,
  type AuthorizerItem,
  type TenantActivationResult
} from '@/api/authorizer'
import FormDialog from './FormDialog.vue'
import { copyToClipboard, displayValue } from '@/utils/format'
import { describeError, envelopeErrorCode } from '@/utils/request'
import { generateInitialPassword, suggestAdminUsername } from '@/utils/initialPassword'

const visible = defineModel<boolean>({ required: false, default: false })

const props = defineProps<{ authorizer: AuthorizerItem | null }>()

const emit = defineEmits<{
  (e: 'activated', result: TenantActivationResult): void
  (e: 'refresh'): void
}>()

const formRef = ref<FormInstance>()
const submitting = ref(false)
const errorText = ref('')
/** HTTP 4xx 时后端业务码只在信封里，界面要区分「用户名已存在」这类可恢复错误只能读它 */
const errorCode = ref<number | undefined>(undefined)
const result = ref<TenantActivationResult | null>(null)
/** 提交出去的那份口令，成功页要让人复制；关窗即清，不写 localStorage */
const issuedPassword = ref('')

const form = reactive<{ adminUsername: string; adminPassword: string; code: string }>({
  adminUsername: '',
  adminPassword: '',
  code: ''
})

const usernameSuggestion = computed(() =>
  props.authorizer ? suggestAdminUsername(props.authorizer.appid, props.authorizer.alias) : 'admin-xxxx'
)

const rules: FormRules = {
  adminUsername: [
    { required: true, message: '请填写管理员用户名', trigger: 'blur' },
    { pattern: /^[A-Za-z0-9_.-]{3,32}$/, message: '只能是字母、数字、下划线、点或中划线，长度 3–32', trigger: 'blur' }
  ],
  adminPassword: [
    { required: true, message: '请填写或生成初始密码', trigger: 'blur' },
    { min: 8, max: 64, message: '密码长度需在 8–64 位之间', trigger: 'blur' }
  ],
  code: [{ pattern: /^[a-z0-9-]{3,32}$/, message: '只能是小写字母、数字或中划线，长度 3–32', trigger: 'blur' }]
}

const summaryLine = computed(() => {
  if (!result.value) return ''
  if (!result.value.alreadyActivated) return '协会管理后台已经开通，下面是第一次登录要用的信息。'
  if (result.value.adminCreated) {
    return '这个小程序的租户之前就建好了，但后台里一个管理员都没有，本次补建了第一个账号——'
      + '下面这份初始密码就是这次填的那个，有效。'
  }
  return '这个小程序此前已经开通过，后台里已有管理员：本次没有新建任何东西，'
    + '你填的初始密码也没有被使用（开通接口不会悄悄改别人的密码）。'
})

const alertType = computed(() => {
  if (!result.value) return 'success'
  if (!result.value.alreadyActivated) return 'success'
  return result.value.adminCreated ? 'warning' : 'info'
})

const alertTitle = computed(() => {
  if (!result.value) return ''
  if (!result.value.alreadyActivated) return '管理后台已开通'
  return result.value.adminCreated ? '租户已存在，本次补建了管理员' : '此前已开通，本次未新建任何东西'
})

const finalHint = computed(() => {
  if (!result.value) return ''
  if (!result.value.alreadyActivated || result.value.adminCreated) {
    return '把上面几项发给协会管理员，登录后第一件事就是改密码。忘了也别紧，用列表里的「重置口令」重发一份。'
  }
  return '口令忘了的话，用列表里的「重置口令」重发一份。'
})

/**
 * 409 在协会后端有三种成因，解法互相冲突，只能按对方原文案分流：
 * 用户名撞了要改名，租户标识撞了要改 code，「正在创建中」是并发抢插（对面其实已经建好了）。
 */
const errorAdvice = computed<'username' | 'code' | 'concurrent' | ''>(() => {
  if (errorCode.value !== 409) return ''
  if (errorText.value.includes('正在创建中')) return 'concurrent'
  return errorText.value.includes('标识') ? 'code' : 'username'
})

function reset(): void {
  form.adminUsername = ''
  form.adminPassword = ''
  form.code = ''
  issuedPassword.value = ''
  errorText.value = ''
  errorCode.value = undefined
  result.value = null
  formRef.value?.clearValidate()
}

watch(visible, (opened) => {
  if (opened) reset()
})

function fillPassword(): void {
  form.adminPassword = generateInitialPassword()
  void formRef.value?.validateField('adminPassword')
}

async function copyValue(value: string | null | undefined, label: string): Promise<void> {
  if (!value) return
  const ok = await copyToClipboard(value)
  ElMessage[ok ? 'success' : 'error'](ok ? `${label}已复制` : '复制失败，请手动选中复制')
}

async function submit(): Promise<void> {
  if (!props.authorizer) return
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  errorText.value = ''
  errorCode.value = undefined
  const code = form.code.trim()
  const payload: ActivateTenantParams = {
    adminUsername: form.adminUsername.trim(),
    adminPassword: form.adminPassword,
    code: code || undefined
  }
  try {
    const activated = await activateAuthorizer(props.authorizer.appid, payload)
    // 口令只在本次真的建号时有效：对面已有管理员时会丢弃我们传的这份
    issuedPassword.value = activated.adminCreated === true ? payload.adminPassword : ''
    result.value = activated
    emit('activated', activated)
  } catch (error) {
    errorCode.value = envelopeErrorCode(error)
    errorText.value = describeError(error)
    // 并发抢插说明对面很可能已经建好了，让列表重新拉一次状态，别让人以为没开通
    if (errorAdvice.value === 'concurrent') emit('refresh')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <FormDialog
    v-model="visible"
    title="开通管理后台"
    width="620px"
    confirm-text="确认开通"
    :loading="submitting"
    :show-footer="!result"
    @confirm="submit"
    @closed="reset"
  >
    <div v-if="authorizer" class="tenant-echo">
      <el-avatar :size="42" :src="authorizer.headImg ?? undefined">
        {{ (authorizer.nickName || authorizer.appid).slice(0, 1) }}
      </el-avatar>
      <div class="tenant-echo__text">
        <span class="strong ellipsis">{{ displayValue(authorizer.nickName, '未命名小程序') }}</span>
        <span class="mono muted">{{ authorizer.appid }}</span>
        <span class="muted ellipsis">
          主体：{{ displayValue(authorizer.principalName, '未刷新') }}
          <template v-if="authorizer.alias"> / 微信号：{{ authorizer.alias }}</template>
        </span>
      </div>
    </div>
    <p class="tenant-tip">
      上面这几项会作为新租户的初始资料送到协会自己的应用后端（名称、微信号、头像、主体），
      协会管理员登录后可以在「协会信息」里改。
    </p>

    <el-alert v-if="errorText" type="error" show-icon :closable="false" class="tenant-block">
      <template #title>
        <span>{{ errorText }}</span>
      </template>
      <template #default>
        <p v-if="errorAdvice === 'username'" class="tenant-advice">
          换一个用户名再试，比如 <span class="mono">{{ usernameSuggestion }}</span>。
          平台内所有协会共用一张账号表，这个名字不能与其他协会重复。
        </p>
        <p v-else-if="errorAdvice === 'code'" class="tenant-advice">
          把「租户标识」改成别的值，或者留空让协会后端按 AppID 生成一个。
        </p>
        <p v-else-if="errorAdvice === 'concurrent'" class="tenant-advice">
          列表已经重新拉过一次。这个开通动作是幂等的，关掉窗口看「管理后台」列，
          仍是未开通就再点一次「激活」，不会建出两个租户。
        </p>
      </template>
    </el-alert>

    <el-form v-if="!result" ref="formRef" :model="form" :rules="rules" label-width="112px">
      <el-form-item label="管理员用户名" prop="adminUsername">
        <el-input
          v-model="form.adminUsername"
          :placeholder="usernameSuggestion"
          maxlength="32"
          clearable
          autocomplete="off"
        />
        <p class="tenant-hint">这个账号就是协会管理后台的第一个管理员，创建后不能改名。</p>
      </el-form-item>
      <el-form-item label="初始密码" prop="adminPassword">
        <div class="tenant-password">
          <el-input
            v-model="form.adminPassword"
            show-password
            maxlength="64"
            autocomplete="new-password"
            placeholder="8–64 位"
          />
          <el-button :icon="Refresh" @click="fillPassword">生成</el-button>
        </div>
        <p class="tenant-hint">
          首次登录会被强制修改；平台不保存这份口令，关掉本窗口就再也看不到了，请先复制发给协会。
        </p>
      </el-form-item>
      <el-form-item label="租户标识" prop="code">
        <el-input
          v-model="form.code"
          placeholder="留空由协会后端按 AppID 生成"
          maxlength="32"
          clearable
          class="mono"
        />
        <p class="tenant-hint">只有协会已经有别的小程序、要把它们归到同一个租户时才需要填。</p>
      </el-form-item>
    </el-form>

    <div v-else class="tenant-result">
      <el-alert
        :type="alertType"
        show-icon
        :closable="false"
        :title="alertTitle"
        :description="summaryLine"
        class="tenant-block"
      />
      <div class="tenant-result__row">
        <span class="tenant-result__label">租户标识</span>
        <span class="mono">{{ displayValue(result.tenantCode) }}</span>
        <el-button text size="small" :icon="CopyDocument" @click="copyValue(result.tenantCode, '租户标识')">
          复制
        </el-button>
      </div>
      <div class="tenant-result__row">
        <span class="tenant-result__label">管理员账号</span>
        <span class="mono">{{ displayValue(result.adminUsername) }}</span>
        <el-button text size="small" :icon="CopyDocument" @click="copyValue(result.adminUsername, '管理员账号')">
          复制
        </el-button>
      </div>
      <div v-if="issuedPassword" class="tenant-result__row">
        <span class="tenant-result__label">初始密码</span>
        <span class="mono">{{ issuedPassword }}</span>
        <el-button text size="small" :icon="CopyDocument" @click="copyValue(issuedPassword, '初始密码')">
          复制
        </el-button>
      </div>
      <div v-if="result.adminLoginUrl" class="tenant-result__row">
        <span class="tenant-result__label">后台地址</span>
        <a
          class="mono tenant-result__link"
          :href="result.adminLoginUrl"
          target="_blank"
          rel="noopener noreferrer"
        >{{ result.adminLoginUrl }}</a>
        <el-button text size="small" :icon="CopyDocument" @click="copyValue(result.adminLoginUrl, '后台地址')">
          复制
        </el-button>
      </div>
      <p class="tenant-hint">
        {{ finalHint }}
      </p>
    </div>
  </FormDialog>
</template>

<style scoped>
.tenant-echo {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 14px;
  border: 1px solid var(--app-border-color);
  border-radius: 8px;
  background: var(--el-fill-color-light);
}

.tenant-echo__text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.tenant-tip,
.tenant-hint {
  margin: 6px 0 0;
  color: var(--app-text-muted);
  font-size: 12px;
  line-height: 1.7;
}

.tenant-tip {
  margin-bottom: 14px;
}

.tenant-advice {
  margin: 0;
  line-height: 1.7;
}

.tenant-block {
  margin-bottom: 14px;
}

.tenant-password {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
}

.tenant-password .el-input {
  flex: 1;
  min-width: 0;
}

.tenant-result__row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 0;
  border-bottom: 1px dashed var(--app-border-color);
}

.tenant-result__row:last-of-type {
  border-bottom: none;
}

.tenant-result__label {
  width: 84px;
  flex-shrink: 0;
  color: var(--app-text-muted);
  font-size: 13px;
}

.tenant-result__link {
  color: var(--el-color-primary);
  text-decoration: none;
  word-break: break-all;
}
</style>
