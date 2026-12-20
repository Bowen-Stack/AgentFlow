<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { adminApi } from '@/api'
import type { KnowledgeCleanupTask } from '@/types/api'
import { describeError, errorText } from '@/api/errors'
import { formatInstant } from '@/utils/instant'

defineOptions({ name: 'KnowledgeCleanupPanel' })

const tasks = ref<KnowledgeCleanupTask[]>([])
const status = ref('')
const tenantId = ref('')
const loading = ref(false)
const retrying = ref<string | null>(null)
const error = ref<string | null>(null)
const errorDetail = ref<string | null>(null)
const notice = ref<string | null>(null)

const STATUS_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'FAILED', label: '失败（FAILED）' },
  { value: 'PENDING', label: '待处理（PENDING）' },
  { value: 'DONE', label: '已完成（DONE）' },
]

const STATUS_LABELS: Record<string, string> = {
  PENDING: '待处理',
  DONE: '已完成',
  FAILED: '失败',
}

function statusLabel(value: string): string {
  return STATUS_LABELS[value] ?? value
}

async function load(): Promise<void> {
  loading.value = true
  error.value = null
  errorDetail.value = null
  try {
    tasks.value = await adminApi.knowledgeCleanup({
      tenantId: tenantId.value.trim() || undefined,
      status: status.value || undefined,
      limit: 200,
    })
  } catch (e) {
    tasks.value = []
    error.value = errorText(e)
    errorDetail.value = describeError(e).detail
  } finally {
    loading.value = false
  }
}

async function retry(task: KnowledgeCleanupTask): Promise<void> {
  if (retrying.value) return
  retrying.value = task.id
  error.value = null
  errorDetail.value = null
  notice.value = null
  try {
    await adminApi.retryKnowledgeCleanup(task.id)
    notice.value = `已重新入队清理任务 ${task.id.slice(0, 8)}（状态将变为待处理）`
    await load()
  } catch (e) {
    error.value = errorText(e)
    errorDetail.value = describeError(e).detail
  } finally {
    retrying.value = null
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
      删除知识库或文档后，向量清理任务写入 outbox，由后台 relay 调用引擎侧清理接口并自动重试；
      连续失败达到上限后状态变为「失败」。这里可以查看任务状态，并对失败任务手动重试。
    </div>

    <div style="display: flex; gap: 8px; align-items: center; margin-bottom: 12px; flex-wrap: wrap">
      <label
        class="af-faint"
        style="font-size: 11px"
      >状态</label>
      <select
        v-model="status"
        class="af-select"
        style="width: 180px"
        aria-label="按清理任务状态筛选"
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
        aria-label="按租户 id 筛选清理任务"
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
              <th>任务</th>
              <th>租户 / 知识库</th>
              <th>触发原因</th>
              <th>状态</th>
              <th>尝试次数</th>
              <th>最后错误</th>
              <th>下次尝试</th>
              <th>创建时间</th>
              <th style="width: 90px">
                操作
              </th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="task in tasks"
              :key="task.id"
            >
              <td
                class="mono"
                style="font-size: 11px"
                :title="task.id"
              >
                {{ task.id.slice(0, 8) }}
                <div
                  v-if="task.documentId"
                  class="af-faint"
                  :title="task.documentId"
                >
                  文档 {{ task.documentId.slice(0, 8) }}
                </div>
                <div
                  v-else
                  class="af-faint"
                >
                  整库
                </div>
              </td>
              <td
                class="mono af-dim"
                style="font-size: 11px"
              >
                <div :title="task.tenantId">
                  {{ task.tenantId.slice(0, 8) }}
                </div>
                <div :title="task.kbId">
                  知识库 {{ task.kbId.slice(0, 8) }}
                </div>
              </td>
              <td
                class="mono af-dim"
                style="font-size: 11px"
              >
                {{ task.reason }}
              </td>
              <td>
                <span
                  class="af-status"
                  :class="{
                    'af-status--running': task.status === 'PENDING',
                    'af-status--failed': task.status === 'FAILED',
                  }"
                >{{ statusLabel(task.status) }}</span>
              </td>
              <td
                class="mono"
                style="font-size: 11px"
              >
                {{ task.attempts }}
              </td>
              <td
                class="af-danger mono"
                style="font-size: 11px; max-width: 240px; word-break: break-word"
              >
                {{ task.lastError ?? '' }}
              </td>
              <td
                class="mono af-dim"
                style="font-size: 11px"
              >
                {{ task.status === 'PENDING' ? formatInstant(task.nextAttemptAt) : '—' }}
              </td>
              <td
                class="mono af-dim"
                style="font-size: 11px"
              >
                {{ formatInstant(task.createdAt) }}
              </td>
              <td>
                <button
                  v-if="task.status === 'FAILED'"
                  class="af-btn af-btn--sm af-btn--primary"
                  :disabled="retrying === task.id"
                  title="重置尝试次数并重新入队"
                  @click="retry(task)"
                >
                  {{ retrying === task.id ? '重试中…' : '重试' }}
                </button>
                <span
                  v-else
                  class="af-faint"
                  style="font-size: 11px"
                >—</span>
              </td>
            </tr>
            <tr v-if="!tasks.length && !loading">
              <td
                colspan="9"
                class="af-faint"
                style="text-align: center; padding: 20px"
              >
                没有符合条件的向量清理任务
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>