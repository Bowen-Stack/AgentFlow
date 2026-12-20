<script setup lang="ts">
import { onMounted, ref } from 'vue'
import ConsoleMasthead from '@/components/design/ConsoleMasthead.vue'
import { executionApi } from '@/api'
import { errorText } from '@/api/errors'
import { formatInstant } from '@/utils/instant'
import type { ExecutionDto } from '@/types/api'

const props = defineProps<{ definitionId?: string }>()

const items = ref<ExecutionDto[]>([])
const status = ref('')
const nextCursor = ref<string | null>(null)
const loading = ref(false)
const error = ref<string | null>(null)

async function load(reset = true): Promise<void> {
  loading.value = true
  error.value = null
  try {
    const page = await executionApi.list({
      status: status.value || undefined,
      definitionId: props.definitionId,
      cursor: reset ? undefined : (nextCursor.value ?? undefined),
    })
    items.value = reset ? page.items : [...items.value, ...page.items]
    nextCursor.value = page.nextCursor
  } catch (e) {
    error.value = errorText(e)
  } finally {
    loading.value = false
  }
}

function statusClass(s: string): string {
  return {
    RUNNING: 'af-status--running',
    FAILED: 'af-status--failed',
    TIMED_OUT: 'af-status--timed_out',
  }[s] ?? ''
}

onMounted(() => load())
</script>

<template>
  <div class="af-page">
    <ConsoleMasthead
      no="05"
      code="EXECUTIONS"
      title="执行"
      zh="运行台账"
      icon="engine"
      aside="每条执行都带节点级输入、输出与耗时；状态只按引擎的权威枚举收敛。"
    />
    <div style="display: flex; gap: 8px; margin-bottom: 16px">
      <select
        v-model="status"
        class="af-select"
        style="width: 160px"
        @change="load()"
      >
        <option value="">
          全部状态
        </option>
        <option
          v-for="s in ['PENDING','RUNNING','SUCCEEDED','FAILED','CANCELLED','TIMED_OUT']"
          :key="s"
          :value="s"
        >
          {{ s }}
        </option>
      </select>
      <button
        class="af-btn"
        :disabled="loading"
        @click="load()"
      >
        刷新
      </button>
    </div>

    <div
      v-if="error"
      class="af-error-box"
      style="margin-bottom: 12px"
    >
      {{ error }}
    </div>

    <div class="af-panel">
      <table class="af-table">
        <thead>
          <tr>
            <th>executionId</th><th>状态</th><th>token</th><th>步数</th>
            <th>错误</th><th>开始</th><th>结束</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="ex in items"
            :key="ex.id"
            style="cursor: pointer"
            @click="$router.push({ name: 'execution-detail', params: { id: ex.id } })"
          >
            <td class="mono af-accent">
              {{ ex.id.slice(0, 8) }}
            </td>
            <td>
              <span
                class="af-status"
                :class="statusClass(ex.status)"
              >{{ ex.status }}</span>
            </td>
            <td class="mono">
              {{ ex.tokenUsed }}
            </td>
            <td class="mono">
              {{ ex.stepsUsed }}
            </td>
            <td class="mono af-danger">
              {{ ex.errorCode ?? '' }}
            </td>
            <td class="mono af-dim">
              {{ formatInstant(ex.startedAt) }}
            </td>
            <td class="mono af-dim">
              {{ formatInstant(ex.finishedAt) }}
            </td>
          </tr>
          <tr v-if="!items.length && !loading">
            <td
              colspan="7"
              class="af-faint"
              style="text-align: center; padding: 24px; line-height: 1.8"
            >
              <template v-if="status">
                当前筛选条件下没有执行记录。
                <button
                  class="af-btn af-btn--sm"
                  style="margin-left: 8px"
                  @click="status = ''; load()"
                >
                  查看全部执行
                </button>
              </template>
              <template v-else-if="definitionId">
                这条工作流还没有执行记录。回到画布点击「运行」发起第一次执行。
                <router-link
                  :to="{ name: 'editor', params: { id: definitionId } }"
                  style="margin-left: 8px"
                >
                  <button class="af-btn af-btn--sm">
                    打开画布
                  </button>
                </router-link>
              </template>
              <template v-else>
                还没有执行记录。到「工作流」列表打开一个工作流，点击「运行」发起第一次执行。
                <router-link
                  :to="{ name: 'workflows' }"
                  style="margin-left: 8px"
                >
                  <button class="af-btn af-btn--sm">
                    去工作流列表
                  </button>
                </router-link>
              </template>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div
      v-if="nextCursor"
      style="margin-top: 12px"
    >
      <button
        class="af-btn"
        :disabled="loading"
        @click="load(false)"
      >
        加载更多
      </button>
    </div>
  </div>
</template>
