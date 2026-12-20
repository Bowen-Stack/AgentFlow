<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import AccountSettingsDialog from '@/components/account/AccountSettingsDialog.vue'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const isLogin = computed(() => route.name === 'login')
const accountOpen = ref(false)

interface ModuleTab {
  label: string
  to: string
  hue: string
  weight: number
  names: string[]
  /** 浅色模块卡上用墨字标签（白字对比度不足）。 */
  ink?: boolean
}

const tabs: ModuleTab[] = [
  { label: '工作流', to: '/workflows', hue: 'var(--af-mod-workflow)', weight: 2.2, ink: true, names: ['workflows', 'editor', 'versions', 'triggers'] },
  { label: '执行', to: '/executions', hue: 'var(--af-mod-execution)', weight: 1.5, ink: true, names: ['executions', 'execution-detail'] },
  { label: '审批', to: '/approvals', hue: 'var(--af-mod-governance)', weight: 1.05, names: ['approvals'] },
  { label: '连接器', to: '/connectors', hue: 'var(--af-mod-connector)', weight: 1.2, names: ['connectors'] },
  { label: '知识库', to: '/knowledge', hue: 'var(--af-mod-knowledge)', weight: 1.0, names: ['knowledge'] },
  { label: '评测', to: '/evals', hue: 'var(--af-mod-eval)', weight: 0.95, names: ['evals'] },
  { label: '用量', to: '/usage', hue: 'var(--af-mod-usage)', weight: 0.85, names: ['usage'] },
  { label: '管理', to: '/admin', hue: 'var(--af-mod-admin)', weight: 0.8, names: ['admin'] },
]

const activeTab = computed(() => tabs.find((t) => t.names.includes(String(route.name))) ?? tabs[0])
const moduleStyle = computed(() => ({ '--af-module': activeTab.value.hue }))

async function logout() {
  await auth.logout()
  void router.push({ name: 'login' })
}
</script>

<template>
  <div class="af-shell">
    <header
      v-if="!isLogin"
      class="af-topbar"
    >
      <div class="af-brand">
        AgentFlow
      </div>
      <select
        class="af-select"
        style="width: auto; min-width: 150px"
        aria-label="切换空间"
        :value="auth.currentSpaceId ?? ''"
        @change="auth.setSpace(($event.target as HTMLSelectElement).value)"
      >
        <option
          v-for="m in auth.user?.memberships ?? []"
          :key="m.tenantId"
          :value="m.tenantId"
        >
          {{ m.name }} · {{ m.role }}
        </option>
      </select>
      <div class="af-spacer" />
      <span class="af-mono-label">cn-east-1 · v0.6</span>
      <span
        class="af-dim"
        style="font-size: 12px"
      >{{ auth.user?.email }}</span>
      <button
        class="af-btn af-btn--sm"
        title="导出我的数据 / 注销账号"
        @click="accountOpen = true"
      >
        账户
      </button>
      <button
        class="af-btn af-btn--sm"
        @click="logout"
      >
        退出
      </button>
    </header>

    <div
      v-if="!isLogin"
      class="af-stage"
      :style="moduleStyle"
    >
      <div class="af-board-mod">
        <div class="af-leaf af-leaf--shell">
          <span class="af-punch af-punch--p1" />
          <span class="af-punch af-punch--p2" />
          <router-view :key="auth.currentSpaceId ?? ''" />
        </div>
      </div>
      <nav class="af-rail">
        <router-link
          v-for="t in tabs"
          :key="t.to"
          :to="t.to"
          class="af-tab"
          :class="{ 'af-tab--active': activeTab.to === t.to, 'af-tab--ink': t.ink }"
          :style="{ background: t.hue, flex: t.weight }"
        >
          <span class="af-tab__hole" />
          <span class="af-tab__lbl">{{ t.label }}</span>
        </router-link>
      </nav>
    </div>

    <main
      v-else
      class="af-main"
    >
      <router-view />
    </main>

    <AccountSettingsDialog
      v-if="accountOpen && !isLogin"
      @close="accountOpen = false"
    />
  </div>
</template>

<style scoped>
.af-stage {
  flex: 1;
  display: flex;
  min-height: 0;
}

.af-board-mod {
  flex: 1;
  min-width: 0;
  overflow: auto;
  padding: 24px 28px 24px 24px;
}

.af-leaf--shell {
  min-height: 100%;
  padding: 30px 40px 26px 64px;
}

.af-punch {
  position: absolute;
  left: 24px;
}

.af-punch--p1 {
  top: 22%;
}

.af-punch--p2 {
  top: 74%;
}

.af-rail {
  width: 64px;
}

.af-tab {
  text-decoration: none;
  min-height: 0;
}

.af-tab:hover {
  text-decoration: none;
  filter: brightness(1.04);
}

.af-tab--active {
  width: 92px;
  margin-left: -28px;
  z-index: 2;
}

@media (max-width: 1024px) {
  .af-stage {
    flex-direction: column-reverse;
  }

  .af-rail {
    width: 100%;
    flex-direction: row;
    padding: 0 8px;
    gap: 2px;
  }

  .af-tab {
    border-radius: var(--af-radius-tab) var(--af-radius-tab) 0 0;
    flex-direction: row;
    padding: 8px 10px;
    gap: 8px;
  }

  .af-tab .af-tab__lbl {
    writing-mode: horizontal-tb;
    letter-spacing: 1px;
  }

  .af-tab .af-tab__hole {
    margin-bottom: 0;
  }

  .af-tab--active {
    width: auto;
    margin-left: 0;
  }
}
</style>
