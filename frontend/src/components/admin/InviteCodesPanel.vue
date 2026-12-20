<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { inviteApi } from '@/api'
import { describeError, type DescribedError } from '@/api/errors'
import { useAuthStore } from '@/stores/auth'
import { formatInstant } from '@/utils/instant'
import type { InviteCreateResult, InviteRole, InviteView } from '@/types/api'

const auth = useAuthStore()

const ROLE_OPTIONS: { value: InviteRole; label: string; hint: string }[] = [
  { value: 'OWNER', label: 'OWNER · 所有者', hint: '仅平台管理员或空间所有者可授予' },
  { value: 'ADMIN', label: 'ADMIN · 管理员', hint: '可管理成员、连接器与发布' },
  { value: 'EDITOR', label: 'EDITOR · 编辑者', hint: '可编辑与运行工作流' },
  { value: 'VIEWER', label: 'VIEWER · 只读', hint: '只能查看与审批' },
]

const STATUS_LABEL: Record<string, string> = {
  ACTIVE: '有效',
  EXPIRED: '已过期',
  EXHAUSTED: '已用完',
  REVOKED: '已吊销',
}

const spaces = computed(() => auth.user?.memberships ?? [])
const targetSpaceId = ref(auth.currentSpaceId ?? spaces.value[0]?.tenantId ?? '')
const role = ref<InviteRole>('EDITOR')
const maxUses = ref(1)
const expiresInDays = ref(7)
const items = ref<InviteView[]>([])
const loading = ref(false)
const creating = ref(false)
const error = ref<DescribedError | null>(null)
const notice = ref<string | null>(null)
const created = ref<InviteCreateResult | null>(null)

async function load(): Promise<void> {
  if (!targetSpaceId.value) {
    items.value = []
    return
  }
  loading.value = true
  error.value = null
  try {
    items.value = await inviteApi.list(targetSpaceId.value)
  } catch (e) {
    error.value = describeError(e)
  } finally {
    loading.value = false
  }
}

watch(targetSpaceId, () => {
  created.value = null
  notice.value = null
  void load()
})

onMounted(() => {
  if (targetSpaceId.value) void load()
})

function localError(text: string): void {
  error.value = { text, hint: null, detail: null, code: null, traceId: null, fields: [] }
}

async function create(): Promise<void> {
  error.value = null
  notice.value = null
  created.value = null
  if (!targetSpaceId.value) {
    localError('请先选择目标空间')
    return
  }
  const uses = Number(maxUses.value)
  const days = Number(expiresInDays.value)
  if (!Number.isInteger(uses) || uses < 1 || uses > 1000) {
    localError('使用次数需为 1 到 1000 之间的整数')
    return
  }
  if (!Number.isInteger(days) || days < 1 || days > 365) {
    localError('有效期需为 1 到 365 天之间的整数')
    return
  }
  creating.value = true
  try {
    created.value = await inviteApi.create({
      spaceId: targetSpaceId.value,
      role: role.value,
      maxUses: uses,
      expiresInDays: days,
    })
    notice.value = `已生成邀请码 ${created.value.codeMask}；明文只显示这一次，请立即保存`
    await load()
  } catch (e) {
    error.value = describeError(e)
  } finally {
    creating.value = false
  }
}

async function copyCode(): Promise<void> {
  if (!created.value) return
  try {
    await navigator.clipboard.writeText(created.value.code)
    notice.value = '已复制邀请码'
  } catch {
    notice.value = '复制失败，请手动选中上方文本框复制'
  }
}

async function revoke(row: InviteView): Promise<void> {
  if (!window.confirm(`吊销邀请码 ${row.codeMask}？吊销后无法再用于注册。`)) return
  error.value = null
  notice.value = null
  try {
    await inviteApi.revoke(row.id)
    notice.value = `已吊销 ${row.codeMask}`
    await load()
  } catch (e) {
    error.value = describeError(e)
  }
}

function statusClass(status: string): string {
  if (status === 'ACTIVE') return 'af-status--running'
  if (status === 'EXPIRED' || status === 'REVOKED') return 'af-status--failed'
  return 'af-status--pending'
}

function creatorLabel(row: InviteView): string {
  if (row.creatorName && row.creatorEmail) return `${row.creatorName}（${row.creatorEmail}）`
  return row.creatorName ?? row.creatorEmail ?? row.createdBy
}
</script>

<template>
  <div>
    <div
      v-if="error"
      class="af-error-box"
      style="margin-bottom: 12px"
      role="alert"
    >
      <div>{{ error.hint ? `${error.text}，${error.hint}` : error.text }}</div>
      <div
        v-if="error.detail"
        class="af-faint"
        style="margin-top: 4px; font-size: 11px; line-height: 1.6"
      >
        后端说明：{{ error.detail }}
      </div>
    </div>

    <div
      v-if="notice"
      class="af-panel"
      style="margin-bottom: 12px; padding: 8px 12px; border-color: var(--af-accent-border)"
    >
      <span class="af-accent">{{ notice }}</span>
    </div>

    <div
      class="af-panel"
      style="padding: 14px; margin-bottom: 14px"
    >
      <div
        class="af-admin-section"
        style="padding: 0 0 8px"
      >
        生成邀请码
        <span class="af-faint">新用户凭邀请码注册后自动加入所选空间并获得对应角色</span>
      </div>
      <div class="af-invite-form">
        <div>
          <label
            class="af-label"
            for="invite-space"
          >目标空间</label>
          <select
            id="invite-space"
            v-model="targetSpaceId"
            class="af-select"
          >
            <option
              v-for="space in spaces"
              :key="space.tenantId"
              :value="space.tenantId"
            >
              {{ space.name }} · {{ space.role }}
            </option>
          </select>
        </div>
        <div>
          <label
            class="af-label"
            for="invite-role"
          >授予角色</label>
          <select
            id="invite-role"
            v-model="role"
            class="af-select"
          >
            <option
              v-for="option in ROLE_OPTIONS"
              :key="option.value"
              :value="option.value"
            >
              {{ option.label }}
            </option>
          </select>
          <div
            class="af-faint"
            style="font-size: 11px; margin-top: 4px"
          >
            {{ ROLE_OPTIONS.find((o) => o.value === role)?.hint }}
          </div>
        </div>
        <div>
          <label
            class="af-label"
            for="invite-max-uses"
          >可使用次数</label>
          <input
            id="invite-max-uses"
            v-model.number="maxUses"
            class="af-input"
            type="number"
            min="1"
            max="1000"
            step="1"
          >
        </div>
        <div>
          <label
            class="af-label"
            for="invite-expires-days"
          >有效期（天）</label>
          <input
            id="invite-expires-days"
            v-model.number="expiresInDays"
            class="af-input"
            type="number"
            min="1"
            max="365"
            step="1"
          >
        </div>
        <div class="af-invite-form__action">
          <button
            class="af-btn af-btn--primary"
            :disabled="creating || !targetSpaceId"
            @click="create"
          >
            {{ creating ? '生成中…' : '生成邀请码' }}
          </button>
        </div>
      </div>

      <div
        v-if="created"
        class="af-panel"
        style="margin-top: 12px; padding: 10px 12px; border-color: var(--af-border-strong)"
      >
        <div
          class="af-faint"
          style="font-size: 11px; margin-bottom: 6px"
        >
          一次性明文邀请码（离开页面后不再显示）
        </div>
        <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
          <input
            class="af-input mono"
            style="flex: 1; min-width: 240px"
            readonly
            aria-label="新生成的邀请码"
            :value="created.code"
          >
          <button
            class="af-btn af-btn--sm af-btn--primary"
            type="button"
            @click="copyCode"
          >
            复制邀请码
          </button>
        </div>
        <div
          class="af-faint"
          style="font-size: 11px; margin-top: 6px"
        >
          角色 {{ created.role }} · 可用 {{ created.maxUses }} 次 · 过期时间 {{ formatInstant(created.expiresAt) }}
        </div>
      </div>
    </div>

    <div class="af-panel">
      <div
        class="af-admin-section"
        style="padding: 12px 14px 8px"
      >
        邀请码列表
        <span class="af-faint">按创建时间倒序；明文与摘要不会回显</span>
      </div>
      <div style="overflow-x: auto">
        <table class="af-table">
          <thead>
            <tr>
              <th>邀请码</th>
              <th>角色</th>
              <th>状态</th>
              <th>已使用</th>
              <th>过期时间</th>
              <th>创建人</th>
              <th>创建时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="row in items"
              :key="row.id"
            >
              <td class="mono">
                {{ row.codeMask }}
                <div
                  v-if="row.spaceName"
                  class="af-faint"
                  style="font-size: 11px"
                >
                  {{ row.spaceName }}
                </div>
              </td>
              <td class="mono">
                {{ row.role }}
              </td>
              <td>
                <span
                  class="af-status"
                  :class="statusClass(row.status)"
                >{{ STATUS_LABEL[row.status] ?? row.status }}</span>
              </td>
              <td class="mono">
                {{ row.usedCount }} / {{ row.maxUses }}
              </td>
              <td class="mono af-dim">
                {{ formatInstant(row.expiresAt) }}
              </td>
              <td
                class="af-faint"
                style="font-size: 12px"
              >
                {{ creatorLabel(row) }}
              </td>
              <td class="mono af-dim">
                {{ formatInstant(row.createdAt) }}
              </td>
              <td>
                <button
                  v-if="!row.revoked"
                  class="af-btn af-btn--sm af-btn--danger"
                  type="button"
                  @click="revoke(row)"
                >
                  吊销
                </button>
                <span
                  v-else
                  class="af-faint"
                  style="font-size: 11px"
                >已吊销</span>
              </td>
            </tr>
            <tr v-if="!items.length">
              <td
                colspan="8"
                class="af-faint"
                style="text-align: center; padding: 20px"
              >
                {{ loading ? '加载中…' : '这个空间还没有邀请码' }}
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<style scoped>
.af-invite-form {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 12px;
  align-items: end;
}

.af-invite-form__action {
  display: flex;
  align-items: flex-end;
}
</style>