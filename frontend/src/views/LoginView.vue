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

const email = ref('')
const password = ref('')
const errorMain = ref('')
const errorDebug = ref('')
const busy = ref(false)
const demoAccounts = ref<DemoAccount[]>([])

const modules = [
  { label: '工作流', hue: 'var(--af-mod-workflow)', note: '画布编排 DAG' },
  { label: '执行', hue: 'var(--af-mod-execution)', note: '事件溯源可重放' },
  { label: '治理', hue: 'var(--af-mod-governance)', note: '审批 · 预算 · 审计' },
] as const

onMounted(async () => {
  try {
    const data = await authApi.bootstrap()
    demoAccounts.value = data.demoAccounts
  } catch {
    // 演示账号是增强信息，取不到不影响正常登录
  }
})

function fill(account: DemoAccount): void {
  email.value = account.email
  password.value = account.password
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
  busy.value = true
  try {
    await auth.login(email.value, password.value)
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
            把智能体流程<br>装订成册。
          </h1>
          <p class="af-login__sub">
            每个模块是一章分隔卡，每次执行是一页可重放的记录。登录即翻开你的工作手册。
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
            登录 · SIGN IN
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
            autocomplete="current-password"
            placeholder="请输入密码"
          >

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
            {{ busy ? '登录中…' : '登录 →' }}
          </button>

          <div
            v-if="demoAccounts.length"
            class="af-login__demo"
          >
            <p class="af-login__demo-title">
              演示账号（点击填入）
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
