<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { adminApi } from '@/api'
import type { SideEffectRecord } from '@/types/api'
import { describeError, errorText } from '@/api/errors'
import { formatInstant } from '@/utils/instant'

defineOptions({ name: 'ExternalCallsPanel' })

const records = ref<SideEffectRecord[]>([])
const status = ref('')
const tenantId = ref('')
const loading = ref(false)
const busyKey = ref<string | null>(null)
const error = ref<string | null>(null)
const errorDetail = ref<string | null>(null)
const notice = ref<string | null>(null)

const STATUS_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'IN_PROGRESS', label: '进行中（IN_PROGRESS）' },
  { value: 'UNKNOWN', label: '结果未知（UNKNOWN）' },
  { value: 'COMPLETED', label: '已完成（COMPLETED）' },
]

const STATUS_LABELS: Record<string, string> = {
  IN_PROGRESS: '进行中',
  UNKNOWN: '结果未知',
  COMPLETED: '已完成',
}

function statusLabel(value: string): string {
  return STATUS_LABELS[value] ?? value
}

function canAct(row: SideEffectRecord): boolean {
  return row.status === 'IN_PROGRESS' || row.status === 'UNKNOWN'
}

async function load(): Promise<void> {
  loading.value = true
  error.value = null
  errorDetail.value = null
  try {
    records.value = await adminApi.sideEffects({
      tenantId: tenantId.value.trim() || undefined,
      status: status.value || undefined,
      limit: 200,
    })
  } catch (e) {
    records.value = []
    error.value = errorText(e)
    errorDetail.value = describeError(e).detail
  } finally {
    loading.value = false
  }
}

async function markUnknown(row: SideEffectRecord): Promise<void> {
  if (busyKey.value) return
  busyKey.value = row.idempotencyKey
  error.value = null
  errorDetail.value = null
  notice.value = null
  const reason = window.prompt('标记为结果未知的原因（将写入审计）', '人工核查：结果未知')
  if (reason === null) return
  try {
    await adminApi.markSideEffectUnknown(row.idempotencyKey, reason)
    notice.value = `已标记为结果未知：${row.idempotencyKey}（后续不会自动重放该外部调用）`
    await load()
  } catch (e) {
    error.value = errorText(e)
    errorDetail.value = describeError(e).detail
  } finally {
    busyKey.value = null
  }
}

async function removeRecord(row: SideEffectRecord): Promise<void> {
  if (busyKey.value) return
  const ok = window.confirm(
    '删除这条外部调用记录后，同一幂等键的下一次调用会被当作全新请求重新发起——'
      + '外部副作用（如支付、发消息）可能重复执行。确认删除？',
  )
  if (!ok) return
  const reason = window.prompt('删除原因（将写入审计，必填）', '')
  if (reason === null) return
  if (!reason.trim()) {
    error.value = '请填写删除原因（该操作会允许同一幂等键重复执行外部副作用）'
    return
  }
  busyKey.value = row.idempotencyKey
  error.value = null
  errorDetail.value = null
  notice.value = null
  try {
    await adminApi.deleteSideEffect(row.idempotencyKey, reason)
    notice.value = `已删除外部调用记录：${row.idempotencyKey}`
    await load()
  } catch (e) {
    error.value = errorText(e)
    errorDetail.value = describeError(e).detail
  } finally {
    busyKey.value = null
  }
}

onMounted(load)
</script>

<template>
  <div>
    <div
      class="af-panel"
      style="padding: 12px 14px; margin-bottom: 12px; font-size: 12px; line-height: 1.7"
    >
      这里列出连接器外部调用的幂等账本（`connector_side_effect`）。
      「进行中」（IN_PROGRESS）的记录如果进程中断可能卡住；「结果未知」（UNKNOWN）的记录不会自动重放。
      对这两类记录可以<strong>标记为结果未知</strong>（阻止自动重试，等待人工对账）或<strong>删除记录</strong>（允许重新调用，
      但外部副作用可能重复执行，请先人工确认上游状态）。
    </div>

    <div style="display: flex; gap: 8px; align-items: center; margin-bottom: 12px; flex-wrap: wrap">
      <label
        class="af-faint"
        style="font-size: 11px"
      >状态</label>
      <select
        v-model="status"
        class="af-select"
        style="width: 190px"
        aria-label="按外部调用状态筛选"
        @change="load"
      >
        <option
          v-for="opt in STATUS_OPTIONS"
          :key="opt.value"
          :value="opt.value"
        >
          {{ opt.label }}
        </option>
      </select>
      <input
        v-model="tenantId"
        class="af-input mono"
        style="width: 220px"
        placeholder="按租户 id 筛选（可选）"
        aria-label="按租户 id 筛选外部调用"
        @keyup.enter="load"
      >
      <button
        class="af-btn af-btn--sm"
        :disabled="loading"
        @click="load"
      >
        {{ loading ? '加载中…' : '刷新' }}
      </button>
    </div>

    <div
      v-if="error"
      class="af-error-box"
      style="margin-bottom: 12px"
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
    <div
      v-if="notice"
      class="af-panel"
      style="margin-bottom: 12px; padding: 8px 12px; border-color: var(--af-accent-border)"
    >
      <span class="af-accent">{{ notice }}</span>
    </div>

    <div
      class="af-panel"
      style="padding: 0"
    >
      <div style="overflow-x: auto">
        <table class="af-table">
          <thead>
            <tr>
              <th>幂等键</th>
              <th>租户</th>
              <th>连接器 / 操作</th>
              <th>状态</th>
              <th>错误码</th>
              <th>租约到期</th>
              <th>更新时间</th>
              <th style="width: 180px">
                操作
              </th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="row in records"
              :key="row.idempotencyKey"
            >
              <td
                class="mono"
                style="font-size: 11px; max-width: 260px; word-break: break-all"
              >
                {{ row.idempotencyKey }}
              </td>
              <td
                class="mono af-dim"
                style="font-size: 11px"
                :title="row.tenantId"
              >
                {{ row.tenantId.slice(0, 8) }}
              </td>
              <td
                class="mono af-dim"
                style="font-size: 11px"
              >
                <div :title="row.connectorId">
                  {{ row.connectorId.slice(0, 8) }}
                </div>
                <div>{{ row.operation }}</div>
              </td>
              <td>
                <span
                  class="af-status"
                  :class="{
                    'af-status--running': row.status === 'IN_PROGRESS',
                    'af-status--failed': row.status === 'UNKNOWN',
                  }"
                >{{ statusLabel(row.status) }}</span>
              </td>
              <td
                class="mono af-danger"
                style="font-size: 11px"
              >
                {{ row.errorCode ?? '' }}
              </td>
              <td
                class="mono af-dim"
                style="font-size: 11px"
              >
                {{ formatInstant(row.leaseExpiresAt) }}
              </td>
              <td
                class="mono af-dim"
                style="font-size: 11px"
              >
                {{ formatInstant(row.updatedAt ?? row.createdAt) }}
              </td>
              <td>
                <template v-if="canAct(row)">
                  <button
                    class="af-btn af-btn--sm"
                    :disabled="busyKey === row.idempotencyKey"
                    title="标记为结果未知：禁止自动重放，等待人工对账"
                    @click="markUnknown(row)"
                  >
                    标记为结果未知
                  </button>
                  <button
                    class="af-btn af-btn--sm af-btn--danger"
                    style="margin-left: 4px"
                    :disabled="busyKey === row.idempotencyKey"
                    title="删除记录以允许重新调用（副作用可能重复执行）"
                    @click="removeRecord(row)"
                  >
                    删除
                  </button>
                </template>
                <span
                  v-else
                  class="af-faint"
                  style="font-size: 11px"
                >无需处置</span>
              </td>
            </tr>
            <tr v-if="!records.length && !loading">
              <td
                colspan="8"
                class="af-faint"
                style="text-align: center; padding: 20px"
              >
                没有符合条件的外部调用记录
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>