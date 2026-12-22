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
  no: string
  names: string[]
}

const tabs: ModuleTab[] = [
  { label: '工作流', to: '/workflows', hue: 'var(--af-mod-workflow)', no: '01', names: ['workflows', 'editor', 'versions', 'triggers'] },
  { label: '执行', to: '/executions', hue: 'var(--af-mod-execution)', no: '02', names: ['executions', 'execution-detail'] },
  { label: '审批', to: '/approvals', hue: 'var(--af-mod-governance)', no: '03', names: ['approvals'] },
  { label: '连接器', to: '/connectors', hue: 'var(--af-mod-connector)', no: '04', names: ['connectors'] },
  { label: '知识库', to: '/knowledge', hue: 'var(--af-mod-knowledge)', no: '05', names: ['knowledge'] },
  { label: '评测', to: '/evals', hue: 'var(--af-mod-eval)', no: '06', names: ['evals'] },
  { label: '用量', to: '/usage', hue: 'var(--af-mod-usage)', no: '07', names: ['usage'] },
  { label: '管理', to: '/admin', hue: 'var(--af-mod-admin)', no: '08', names: ['admin'] },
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
        <!-- 图纸内框（细双线） -->
        <span class="af-sheet-frame" aria-hidden="true" />
        <div class="af-leaf af-leaf--shell">
          <span class="af-punch af-punch--p1" />
          <span class="af-punch af-punch--p2" />
          <router-view :key="auth.currentSpaceId ?? ''" />
        </div>
        <!-- 图纸标题栏（右下角） -->
        <div class="af-title-block" aria-hidden="true">
          <div><span>图号</span><b>AF-V0.6</b></div>
          <div><span>分区</span><b>{{ activeTab.no }} / {{ activeTab.label }}</b></div>
          <div><span>比例</span><b>1:1</b></div>
        </div>
      </div>
      <nav class="af-rail">
        <router-link
          v-for="t in tabs"
          :key="t.to"
          :to="t.to"
          class="af-tab"
          :class="{ 'af-tab--active': activeTab.to === t.to }"
          :style="{ '--af-module': t.hue }"
        >
          <span class="af-tab__lbl">{{ t.label }}</span>
          <span class="af-tab__no">{{ t.no }}</span>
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
  padding: 26px 30px 30px 26px;
  position: relative;
}

/* 图纸内框：距边缘 10px 的细线框，四角留定位十字 */
.af-sheet-frame {
  position: absolute;
  inset: 10px;
  border: 1px solid var(--af-border);
  pointer-events: none;
  z-index: 0;
}

.af-sheet-frame::before,
.af-sheet-frame::after {
  content: '';
  position: absolute;
  width: 16px;
  height: 16px;
  border-color: var(--af-accent);
  border-style: solid;
}

.af-sheet-frame::before {
  top: -1px;
  left: -1px;
  border-width: 1px 0 0 1px;
}

.af-sheet-frame::after {
  bottom: -1px;
  right: -1px;
  border-width: 0 1px 1px 0;
}

.af-leaf--shell {
  min-height: 100%;
  padding: 32px 40px 30px 60px;
  position: relative;
  z-index: 1;
}

/* 定位角标 */
.af-punch {
  position: absolute;
  left: 24px;
  transform: rotate(45deg);
}

.af-punch--p1 {
  top: 22%;
}

.af-punch--p2 {
  top: 74%;
}

/* 图纸标题栏 */
.af-title-block {
  position: absolute;
  right: 12px;
  bottom: 12px;
  z-index: 2;
  display: flex;
  font-family: var(--af-mono);
  font-size: 10px;
  border: 1px solid var(--af-border-strong);
  background: var(--af-bg);
}

.af-title-block div {
  padding: 5px 10px;
  border-right: 1px solid var(--af-border);
  display: flex;
  gap: 8px;
}

.af-title-block div:last-child {
  border-right: 0;
}

.af-title-block span {
  color: var(--af-text-faint);
}

.af-title-block b {
  color: var(--af-accent);
  font-weight: 600;
}

.af-rail {
  width: 64px;
}

.af-tab {
  text-decoration: none;
  min-height: 0;
  border-radius: 0;
  padding: 12px 0 10px;
  flex: 1;
  justify-content: center;
  color: var(--af-text-dim);
  background: var(--af-surface);
  border-top: 1px solid var(--af-border);
  border-bottom: 1px solid var(--af-border);
}

.af-tab:hover {
  text-decoration: none;
  background: var(--af-raised);
  color: var(--af-text);
}

.af-tab--active {
  background: var(--af-raised);
  color: var(--af-accent);
  width: 76px;
  margin-left: -12px;
  z-index: 2;
}

.af-tab__no {
  font-family: var(--af-mono);
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.1em;
  margin-top: 8px;
  color: var(--af-module);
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
    border-left: 0 !important;
    flex-direction: row;
    padding: 8px 10px;
    gap: 8px;
    border-radius: 0;
  }

  .af-tab .af-tab__lbl {
    writing-mode: horizontal-tb;
    letter-spacing: 1px;
  }

  .af-tab__no {
    margin-top: 0;
  }

  .af-tab--active {
    width: auto;
    margin-left: 0;
  }

  .af-title-block {
    display: none;
  }
}
</style>
