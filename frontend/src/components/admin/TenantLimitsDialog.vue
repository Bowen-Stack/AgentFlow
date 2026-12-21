<script setup lang="ts">
import { ref } from 'vue'
import { adminApi } from '@/api'
import type { AdminTenantUsage } from '@/api'
import { describeError, errorText } from '@/api/errors'

defineOptions({ name: 'TenantLimitsDialog' })

const props = defineProps<{ tenant: AdminTenantUsage }>()
const emit = defineEmits<{ close: []; saved: [tenantId: string] }>()

const callLimit = ref(String(props.tenant.ownCallLimit ?? -1))
const tokenLimit = ref(String(props.tenant.ownTokenLimit ?? -1))
const busy = ref(false)
const error = ref<string | null>(null)
const errorDetail = ref<string | null>(null)

function effectiveText(value: number | null | undefined): string {
  if (value == null || value < 0) return '不限'
  if (value === 0) return '禁止'
  return value.toLocaleString('en-US')
}

function parseLimit(raw: string | number, label: string): number | null {
  const text = String(raw ?? '').trim()
  if (!text) {
    error.value = `请填写${label}（-1 表示不限，0 表示禁止）`
    return null
  }
  if (!/^-?\d+$/.test(text)) {
    error.value = `${label}必须是整数（-1 表示不限，0 表示禁止）`
    return null
  }
  const n = Number(text)
  if (n < -1) {
    error.value = `${label}不能小于 -1（-1 表示不限，0 表示禁止）`
    return null
  }
  if (!Number.isSafeInteger(n)) {
    error.value = `${label}数值过大`
    return null
  }
  return n
}

async function save(): Promise<void> {
  if (busy.value) return
  error.value = null
  errorDetail.value = null
  const calls = parseLimit(callLimit.value, '月度调用次数上限')
  if (calls === null) return
  const tokens = parseLimit(tokenLimit.value, '月度 token 上限')
  if (tokens === null) return
  busy.value = true
  try {
    await adminApi.updateTenantLimits(props.tenant.tenantId, {
      callLimit: calls,
      tokenLimit: tokens,
    })
    emit('saved', props.tenant.tenantId)
  } catch (e) {
    error.value = errorText(e)
    errorDetail.value = describeError(e).detail
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div
    class="af-modal-backdrop"
    @click.self="emit('close')"
  >
    <div
      class="af-panel af-modal af-limits"
      role="dialog"
      aria-label="编辑租户月度限额"
    >
      <div style="display: flex; align-items: center; gap: 8px">
        <div
          class="af-page-title"
          style="margin: 0"
        >
          编辑月度限额
        </div>
        <div class="af-spacer" />
        <button
          class="af-btn af-btn--sm"
          title="关闭"
          @click="emit('close')"
        >
          ×
        </button>
      </div>
      <p
        class="af-dim"
        style="margin: 4px 0 10px; font-size: 12px"
      >
        租户 <span class="mono">{{ tenant.name }}</span>
        <span class="af-faint">（{{ tenant.type }} · {{ tenant.tenantId }}）</span>
      </p>
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.7; margin: 0 0 10px"
      >
        这里设置该租户<strong>自己的</strong>月度限额：<code>-1</code> 表示该维度不限，<code>0</code> 表示禁止（额度为零），正整数为上限；修改会同步当前账期与后续账期。
        子空间取继承链上的最小值，当前有效限额为
        <span class="mono">{{ effectiveText(tenant.effectiveCallLimit) }} calls / {{ effectiveText(tenant.effectiveTokenLimit) }} tokens</span>
        <template v-if="tenant.inherited">
          （来自继承：{{ tenant.limitedByCallName ?? tenant.limitedByCall ?? '上级空间' }} / {{ tenant.limitedByTokenName ?? tenant.limitedByToken ?? '上级空间' }}）
        </template>
        。仅当本租户自己的限额不高于上级时才会生效。
      </p>

      <div
        v-if="error"
        class="af-error-box"
        style="margin-bottom: 10px"
      >
        <div>{{ error }}</div>
        <div
          v-if="errorDetail"
          class="af-faint"
          style="margin-top: 4px; font-size: 11px"
        >
          后端说明：{{ errorDetail }}
        </div>
      </div>

      <label class="af-label">月度调用次数上限（calls，-1 = 不限，0 = 禁止）</label>
      <input
        v-model="callLimit"
        class="af-input mono"
        type="number"
        min="-1"
        step="1"
        @keyup.enter="save"
      >
      <label class="af-label">月度 token 上限（tokens，-1 = 不限，0 = 禁止）</label>
      <input
        v-model="tokenLimit"
        class="af-input mono"
        type="number"
        min="-1"
        step="1"
        @keyup.enter="save"
      >

      <div style="display: flex; gap: 8px; justify-content: flex-end; margin-top: 14px">
        <button
          class="af-btn af-btn--sm"
          :disabled="busy"
          @click="emit('close')"
        >
          取消
        </button>
        <button
          class="af-btn af-btn--sm af-btn--primary"
          :disabled="busy"
          @click="save"
        >
          {{ busy ? '保存中…' : '保存限额' }}
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.af-modal-backdrop {
  position: fixed;
  inset: 0;
  background: var(--af-backdrop);
  display: grid;
  place-items: center;
  z-index: 30;
}

.af-limits {
  width: 480px;
  max-width: calc(100vw - 32px);
  padding: 18px;
}
</style>