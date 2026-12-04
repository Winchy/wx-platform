<script lang="ts">
export default { name: 'ResetAdminPasswordDialog' }
</script>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { CopyDocument, Refresh } from '@element-plus/icons-vue'

import {
  resetTenantAdminPassword,
  type AdminPasswordResetResult,
  type AuthorizerItem
} from '@/api/authorizer'
import FormDialog from './FormDialog.vue'
import { copyToClipboard, displayValue } from '@/utils/format'
import { describeError, envelopeErrorCode } from '@/utils/request'
import { generateInitialPassword } from '@/utils/initialPassword'

const visible = defineModel<boolean>({ required: false, default: false })

const props = defineProps<{ authorizer: AuthorizerItem | null }>()

const emit = defineEmits<{ (e: 'reset', result: AdminPasswordResetResult): void }>()

const formRef = ref<FormInstance>()
const submitting = ref(false)
const errorText = ref('')
/** 404 的解法是「用户名填错了或这个后台的管理员不是他」，值得单独指出来 */
const adminNotFound = ref(false)
const result = ref<AdminPasswordResetResult | null>(null)
/** 只活在这个 ref 里：不落库、不进 localStorage，关窗即清 */
const newPassword = ref('')

const form = reactive<{ adminUsername: string; adminPassword: string }>({ adminUsername: '', adminPassword: '' })

const rules: FormRules = {
  adminUsername: [{ pattern: /^[A-Za-z0-9_.-]{3,32}$/, message: '只能是字母、数字、下划线、点或中划线，长度 3–32', trigger: 'blur' }],
  adminPassword: [
    { required: true, message: '请填写或生成新密码', trigger: 'blur' },
    { min: 8, max: 64, message: '密码长度需在 8–64 位之间', trigger: 'blur' }
  ]
}

function reset(): void {
  form.adminUsername = ''
  form.adminPassword = ''
  newPassword.value = ''
  errorText.value = ''
  adminNotFound.value = false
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
  adminNotFound.value = false
  const username = form.adminUsername.trim()
  try {
    const changed = await resetTenantAdminPassword(props.authorizer.appid, {
      adminPassword: form.adminPassword,
      adminUsername: username || undefined
    })
    newPassword.value = form.adminPassword
    result.value = changed
    emit('reset', changed)
  } catch (error) {
    adminNotFound.value = envelopeErrorCode(error) === 404
    errorText.value = describeError(error)
  } finally {
    submitting.value = false
  }
}

const tenantHint = computed(() =>
  props.authorizer?.tenantCode
    ? `租户：${displayValue(props.authorizer.tenantCode)}（管理员用户名留空时重置这个租户的第一个管理员）`
    : '管理员用户名留空时重置这个后台的第一个管理员。'
)
</script>

<template>
  <FormDialog
    v-model="visible"
    title="重置管理后台密码"
    width="560px"
    confirm-text="确认重置"
    :loading="submitting"
    :show-footer="!result"
    @confirm="submit"
    @closed="reset"
  >
    <template v-if="!result">
      <el-alert
        type="warning"
        show-icon
        :closable="false"
        title="重置后这个后台的旧登录状态会全部作废"
        description="协会管理员需要用新密码重新登录，登录后第一件事是改密码。请把新密码直接交给协会，别在群里转发。"
        class="reset-block"
      />
      <p class="reset-tip">{{ tenantHint }}</p>

      <el-alert v-if="errorText" type="error" show-icon :closable="false" class="reset-block">
        <template #title>
          <span>{{ errorText }}</span>
        </template>
        <template #default>
          <p v-if="adminNotFound" class="reset-advice">
            确认一下用户名有没有填错：留空会重置这个租户的第一个管理员，填了就必须与后台里的账号完全一致。
          </p>
        </template>
      </el-alert>

      <el-form ref="formRef" :model="form" :rules="rules" label-width="112px">
        <el-form-item label="管理员用户名" prop="adminUsername">
          <el-input
            v-model="form.adminUsername"
            placeholder="留空则重置第一个管理员"
            maxlength="32"
            clearable
            autocomplete="off"
          />
        </el-form-item>
        <el-form-item label="新密码" prop="adminPassword">
          <div class="reset-password">
            <el-input
              v-model="form.adminPassword"
              show-password
              maxlength="64"
              autocomplete="new-password"
              placeholder="8–64 位"
            />
            <el-button :icon="Refresh" @click="fillPassword">生成</el-button>
          </div>
          <p class="reset-tip">平台不保存这份密码，关掉本窗口就再也看不到了，请先复制发给协会。</p>
        </el-form-item>
      </el-form>
    </template>

    <div v-else class="reset-result">
      <el-alert
        type="success"
        show-icon
        :closable="false"
        title="密码已重置"
        description="该账号此前的登录状态已作废，需要用新密码重新登录，登录后会被要求先改密码。"
        class="reset-block"
      />
      <div class="reset-result__row">
        <span class="reset-result__label">管理员账号</span>
        <span class="mono">{{ displayValue(result.adminUsername) }}</span>
        <el-button text size="small" :icon="CopyDocument" @click="copyValue(result.adminUsername, '管理员账号')">
          复制
        </el-button>
      </div>
      <div class="reset-result__row">
        <span class="reset-result__label">新密码</span>
        <span class="mono">{{ newPassword }}</span>
        <el-button text size="small" :icon="CopyDocument" @click="copyValue(newPassword, '新密码')">
          复制
        </el-button>
      </div>
      <p class="reset-tip">这份密码只显示这一次，关掉窗口就查不到了。</p>
    </div>
  </FormDialog>
</template>

<style scoped>
.reset-block {
  margin-bottom: 14px;
}

.reset-tip {
  margin: 6px 0 0;
  color: var(--app-text-muted);
  font-size: 12px;
  line-height: 1.7;
}

.reset-advice {
  margin: 0;
  line-height: 1.7;
}

.reset-password {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
}

.reset-password .el-input {
  flex: 1;
  min-width: 0;
}

.reset-result__row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 0;
  border-bottom: 1px dashed var(--app-border-color);
}

.reset-result__row:last-of-type {
  border-bottom: none;
}

.reset-result__label {
  width: 84px;
  flex-shrink: 0;
  color: var(--app-text-muted);
  font-size: 13px;
}
</style>
