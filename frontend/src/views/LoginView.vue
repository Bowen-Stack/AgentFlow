<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { authApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import { errorDebugInfo, errorText } from '@/api/errors'
import type { DemoAccount } from '@/types/api'

const auth = useAuthStore()
const router = useRouter()
const route = useRoute()

type Mode = 'login' | 'register'

const mode = ref<Mode>('login')
const email = ref('')
const password = ref('')
const confirmPassword = ref('')
const displayName = ref('')
const inviteCode = ref('')
const errorMain = ref('')
const errorDebug = ref('')
const infoNotice = ref('')
const busy = ref(false)
const inviteRegistrationEnabled = ref(false)
const demoAccounts = ref<DemoAccount[]>([])

const modules = [
  { label: '工作流', hue: 'var(--af-mod-workflow)', note: '画布编排 DAG' },
  { label: '执行', hue: 'var(--af-mod-execution)', note: '事件溯源可重放' },
  { label: '治理', hue: 'var(--af-mod-governance)', note: '审批 · 预算 · 审计' },
] as const

onMounted(async () => {
  try {
    const msg = window.sessionStorage.getItem('af.account.deleted')
    if (msg) {
      infoNotice.value = msg
      window.sessionStorage.removeItem('af.account.deleted')
    }
  } catch {
    // 无存储环境忽略
  }
  const [cfg, boot] = await Promise.allSettled([authApi.config(), authApi.bootstrap()])
  if (cfg.status === 'fulfilled') {
    inviteRegistrationEnabled.value = cfg.value.inviteRegistrationEnabled
  }
  if (boot.status === 'fulfilled') {
    demoAccounts.value = boot.value.demoAccounts ?? []
  }
})

/** 演示账号只带回账号名；点击仅填入邮箱，口令由用户自行输入（咨询管理员或看启动输出）。 */
function fill(account: DemoAccount): void {
  email.value = account.email
}

function toggleMode(): void {
  mode.value = mode.value === 'login' ? 'register' : 'login'
  errorMain.value = ''
  errorDebug.value = ''
  password.value = ''
  confirmPassword.value = ''
}

function validateRegistration(): string | null {
  const mail = email.value.trim()
  if (!mail || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(mail)) return '请输入有效的邮箱地址'
  if (!displayName.value.trim()) return '请输入显示名'
  if (!inviteCode.value.trim()) return '请输入邀请码'
  if (password.value.length < 8) return '密码至少需要 8 位'
  if (password.value.length > 72) return '密码不能超过 72 位'
  if (!/[A-Za-z]/.test(password.value) || !/\d/.test(password.value)) {
    return '密码需同时包含字母和数字'
  }
  if (password.value !== confirmPassword.value) return '两次输入的密码不一致'
  return null
}

/** next 只接受站内绝对路径：必须以单个 / 开头，排除 //（协议相对外链）与反斜杠。 */
function safeNext(raw: unknown): string {
  if (
    typeof raw !== 'string'
    || !raw.startsWith('/')
    || raw.startsWith('//')
    || raw.includes(String.fromCharCode(92))
  ) {
    return '/workflows'
  }
  return raw
}

async function submit(): Promise<void> {
  errorMain.value = ''
  errorDebug.value = ''
  if (mode.value === 'register') {
    const problem = validateRegistration()
    if (problem) {
      errorMain.value = problem
      return
    }
  }
  busy.value = true
  try {
    if (mode.value === 'login') {
      await auth.login(email.value, password.value)
    } else {
      await auth.register({
        email: email.value.trim(),
        password: password.value,
        displayName: displayName.value.trim(),
        inviteCode: inviteCode.value.trim(),
      })
    }
    void router.push(safeNext(route.query.next))
  } catch (e) {
    errorMain.value = errorText(e)
    errorDebug.value = errorDebugInfo(e)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="af-login">
    <div class="af-login__board">
      <div class="af-leaf af-login__leaf">
        <span class="af-punch af-login__punch af-login__punch--p1" />
        <span class="af-punch af-login__punch af-login__punch--p2" />

        <div class="af-login__intro">
          <div class="af-brand af-login__brand">
            AgentFlow
          </div>
          <h1 class="af-login__h1">
            把智能体流程<br>绘成一张装配图。
          </h1>
          <p class="af-login__sub">
            每个节点是一个标注部件，每次执行是一条可回放的管线。登录即摊开你的图纸。
          </p>
          <div class="af-login__modules">
            <div
              v-for="m in modules"
              :key="m.label"
              class="af-login__module"
            >
              <span
                class="af-login__swatch"
                :style="{ background: m.hue }"
              />
              <span class="af-login__module-label">{{ m.label }}</span>
              <span class="af-login__module-note">{{ m.note }}</span>
            </div>
          </div>
          <span class="af-mono-label af-login__ver">cn-east-1 · v0.6 · ACETATE EDITION</span>
        </div>

        <form
          class="af-login__form"
          @submit.prevent="submit"
        >
          <div class="af-mhead af-login__formhead">
            {{ mode === 'login' ? '登录 · SIGN IN' : '邀请码注册 · JOIN WITH INVITE' }}
          </div>
          <label
            class="af-label"
            for="login-email"
          >邮箱</label>
          <input
            id="login-email"
            v-model="email"
            class="af-input"
            type="email"
            required
            autocomplete="username"
            placeholder="you@example.com"
          >

          <template v-if="mode === 'register'">
            <label
              class="af-label"
              for="register-display-name"
            >显示名</label>
            <input
              id="register-display-name"
              v-model="displayName"
              class="af-input"
              type="text"
              required
              maxlength="128"
              autocomplete="name"
              placeholder="团队里显示的名字"
            >

            <label
              class="af-label"
              for="register-invite-code"
            >邀请码</label>
            <input
              id="register-invite-code"
              v-model="inviteCode"
              class="af-input mono"
              type="text"
              required
              maxlength="256"
              autocomplete="off"
              placeholder="AF-..."
            >
          </template>

          <label
            class="af-label"
            for="login-password"
          >密码</label>
          <input
            id="login-password"
            v-model="password"
            class="af-input"
            type="password"
            required
            :autocomplete="mode === 'login' ? 'current-password' : 'new-password'"
            :placeholder="mode === 'login' ? '请输入密码' : '至少 8 位，包含字母和数字'"
          >

          <template v-if="mode === 'register'">
            <label
              class="af-label"
              for="register-confirm-password"
            >确认密码</label>
            <input
              id="register-confirm-password"
              v-model="confirmPassword"
              class="af-input"
              type="password"
              required
              autocomplete="new-password"
              placeholder="再输入一次密码"
            >
          </template>

          <div
            v-if="infoNotice"
            class="af-panel"
            style="margin-bottom: 10px; padding: 8px 10px; border-color: var(--af-accent-border)"
            role="status"
          >
            <span class="af-accent">{{ infoNotice }}</span>
          </div>

          <div
            v-if="errorMain"
            class="af-error-box af-login__error"
            role="alert"
          >
            <span class="af-login__error-main">{{ errorMain }}</span>
            <span
              v-if="errorDebug"
              class="mono af-login__debug"
            >{{ errorDebug }}</span>
          </div>

          <button
            class="af-btn af-btn--primary af-login__submit"
            :disabled="busy"
            type="submit"
          >
            {{
              busy
                ? (mode === 'login' ? '登录中…' : '注册中…')
                : (mode === 'login' ? '登录 →' : '注册并登录 →')
            }}
          </button>

          <button
            v-if="inviteRegistrationEnabled"
            class="af-btn af-btn--sm af-login__switch"
            type="button"
            @click="toggleMode"
          >
            {{ mode === 'login' ? '使用邀请码注册' : '返回登录' }}
          </button>

          <div
            v-if="mode === 'login' && demoAccounts.length"
            class="af-login__demo"
          >
            <p class="af-login__demo-title">
              演示账号（点击填入邮箱）
            </p>
            <button
              v-for="account in demoAccounts"
              :key="account.email"
              class="af-login__demo-item"
              type="button"
              @click="fill(account)"
            >
              <span class="af-login__demo-label">{{ account.label }}</span>
              <span class="af-faint mono">{{ account.email }}</span>
            </button>
            <p class="af-login__demo-hint">
              演示口令请咨询管理员或查看本地启动输出。
            </p>
          </div>
        </form>
      </div>
    </div>
  </div>
</template>

<style scoped>
.af-login {
  min-height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 40px 24px;
}

.af-login__board {
  width: 100%;
  max-width: 920px;
  background: var(--af-mod-workflow);
  border: 1px solid var(--af-ink);
  box-shadow: var(--af-shadow-board);
  padding: 22px;
}

.af-login__leaf {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0;
  padding: 36px 40px 36px 64px;
  position: relative;
}

.af-login__punch {
  position: absolute;
  left: 24px;
}

.af-login__punch--p1 {
  top: 24%;
}

.af-login__punch--p2 {
  top: 72%;
}

.af-login__intro {
  padding-right: 36px;
  border-right: 1px solid var(--af-border);
  display: flex;
  flex-direction: column;
}

.af-login__brand {
  font-size: 22px;
}

.af-login__h1 {
  font-size: 34px;
  line-height: 1.1;
  letter-spacing: 0.02em;
  margin: 20px 0 12px;
}

.af-login__sub {
  font-size: 14px;
  color: var(--af-text-dim);
  font-style: italic;
  margin: 0 0 24px;
}

.af-login__modules {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-bottom: 24px;
}

.af-login__module {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
}

.af-login__swatch {
  width: 14px;
  height: 14px;
  border: 1px solid var(--af-ink);
  border-radius: 3px;
  flex: none;
}

.af-login__module-label {
  font-family: var(--af-font-display);
  font-weight: 700;
  letter-spacing: 0.04em;
}

.af-login__module-note {
  color: var(--af-text-faint);
  font-size: 12px;
}

.af-login__ver {
  margin-top: auto;
}

.af-login__form {
  padding-left: 36px;
  display: flex;
  flex-direction: column;
}

.af-login__formhead {
  margin: 0 0 18px;
}

.af-login__error {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin-top: 14px;
}

.af-login__debug {
  font-size: 11px;
  color: var(--af-on-danger);
}

.af-login__submit {
  width: 100%;
  margin-top: 18px;
}

.af-login__switch {
  width: 100%;
  margin-top: 10px;
}

.af-login__demo {
  margin-top: 22px;
  padding-top: 16px;
  border-top: 1px solid var(--af-border);
}

.af-login__demo-title {
  margin: 0 0 8px;
  font-size: 12px;
  color: var(--af-text-faint);
}

.af-login__demo-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  padding: 8px 10px;
  font: inherit;
  color: var(--af-text-dim);
  text-align: left;
  cursor: pointer;
  background: transparent;
  border: 1px solid transparent;
  border-radius: var(--af-radius-sm);
}

.af-login__demo-item:hover {
  background: var(--af-tint-primary);
  border-color: var(--af-border-strong);
}

.af-login__demo-label {
  font-size: 12px;
  color: var(--af-text);
  font-family: var(--af-font-display);
  font-weight: 700;
}

.af-login__demo-hint {
  margin: 8px 0 0;
  font-size: 11px;
  color: var(--af-text-faint);
}

@media (max-width: 860px) {
  .af-login__leaf {
    grid-template-columns: 1fr;
    padding: 32px 28px 32px 56px;
  }

  .af-login__intro {
    padding-right: 0;
    border-right: 0;
    border-bottom: 1px solid var(--af-border);
    padding-bottom: 24px;
    margin-bottom: 24px;
  }

  .af-login__form {
    padding-left: 0;
  }
}
</style>