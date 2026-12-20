<script setup lang="ts">
import { ref } from 'vue'
import { adminApi } from '@/api'
import type { RetentionRunReport } from '@/types/api'
import { describeError, errorText } from '@/api/errors'

defineOptions({ name: 'RetentionPanel' })

const running = ref(false)
const error = ref<string | null>(null)
const errorDetail = ref<string | null>(null)
const notice = ref<string | null>(null)
const report = ref<RetentionRunReport | null>(null)

const CONFIG_ROWS = [
  { env: 'AF_RETENTION_ENABLED', def: 'true', desc: '是否启用定时保留期任务' },
  { env: 'AF_RETENTION_EXECUTION_DAYS', def: '90', desc: '终态执行 / 节点索引保留天数；0 表示不清理（先归档到 *_archive 再删除在线行）' },
  { env: 'AF_RETENTION_AUDIT_DAYS', def: '0', desc: '审计事件保留天数；0 表示永久保留。开启前需 DBA 移除 append-only 触发器并授权 DELETE' },
  { env: 'AF_RETENTION_EVENT_DAYS', def: '90', desc: '引擎侧事件保留天数（由 engine-api 执行，workflow-service 只透出配置）' },
  { env: 'AF_RETENTION_NODE_IO_DAYS', def: '90', desc: '节点 I/O 保留天数（由 engine-api 执行）' },
  { env: 'AF_RETENTION_BATCH_SIZE', def: '500', desc: '每批归档 / 删除的行数' },
  { env: 'AF_RETENTION_CRON', def: '0 15 3 * * *', desc: '定时任务 cron（默认每天 03:15）' },
]

const REPORT_ROWS: { key: keyof RetentionRunReport; label: string }[] = [
  { key: 'enabled', label: '任务是否启用' },
  { key: 'executionDays', label: '执行索引保留天数' },
  { key: 'auditDays', label: '审计保留天数（0=永久）' },
  { key: 'eventDays', label: '事件保留天数（引擎侧）' },
  { key: 'nodeIoDays', label: '节点 I/O 保留天数（引擎侧）' },
  { key: 'eventsHandledByEngine', label: '事件清理由引擎执行' },
  { key: 'nodesArchived', label: '本轮归档节点数' },
  { key: 'executionsArchived', label: '本轮归档执行数' },
  { key: 'nodesDeleted', label: '本轮删除在线节点数' },
  { key: 'executionsDeleted', label: '本轮删除在线执行数' },
  { key: 'auditDeleted', label: '本轮清理审计数' },
]

function display(value: unknown): string {
  if (value === undefined || value === null) return '—'
  if (typeof value === 'boolean') return value ? '是' : '否'
  return String(value)
}

async function runNow(): Promise<void> {
  if (running.value) return
  const ok = window.confirm(
    '将立即执行一轮归档 / 清理：超过保留期的终态执行与节点会先写入归档表，再从在线表删除；'
      + '审计清理仅在配置了保留天数且数据库允许删除时生效。确认继续？',
  )
  if (!ok) return
  running.value = true
  error.value = null
  errorDetail.value = null
  notice.value = null
  try {
    report.value = await adminApi.runRetention()
    notice.value = '已完成一轮保留期归档 / 清理'
  } catch (e) {
    error.value = errorText(e)
    errorDetail.value = describeError(e).detail
  } finally {
    running.value = false
  }
}
</script>

<template>
  <div>
    <div
      class="af-panel"
      style="padding: 12px 14px; margin-bottom: 12px"
    >
      <div
        class="af-admin-section"
        style="padding: 0 0 8px"
      >
        数据保留期与手动归档
        <span class="af-faint">超过保留期的终态执行 / 节点先归档到 *_archive 表，再从在线表删除</span>
      </div>
      <p
        class="af-faint"
        style="font-size: 12px; line-height: 1.7; margin: 0 0 10px"
      >
        保留期配置位于 <span class="mono">workflow-service/src/main/resources/application.yml</span>
        的 <span class="mono">agentflow.retention.*</span>（本地示例见
        <span class="mono">ops/env/local.env.example</span>，生产通过部署环境变量注入）；
        完整的数据保留期、归档表、审计清理前置条件与回滚说明见
        <span class="mono">docs/03-operations/retention.md</span>。
        后台默认每天 03:15 自动执行；下面的按钮用于运维排查或演练时手动触发一轮。
      </p>
      <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
        <button
          class="af-btn af-btn--sm af-btn--primary"
          :disabled="running"
          @click="runNow"
        >
          {{ running ? '执行中…' : '立即执行一轮归档' }}
        </button>
        <span
          class="af-faint"
          style="font-size: 11px"
        >
          仅平台管理员可操作；任务可重复执行，先归档再删除，不会删除未过保留期的数据
        </span>
      </div>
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
      v-if="report"
      class="af-panel"
      style="margin-bottom: 12px"
    >
      <div class="af-admin-section">
        本轮报告
      </div>
      <table class="af-table">
        <tbody>
          <tr
            v-for="row in REPORT_ROWS"
            :key="row.key"
          >
            <td style="width: 260px">
              {{ row.label }}
            </td>
            <td class="mono">
              {{ display(report[row.key]) }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div class="af-panel">
      <div class="af-admin-section">
        保留期配置位置（环境变量）
      </div>
      <table class="af-table">
        <thead>
          <tr>
            <th>环境变量</th>
            <th>默认值</th>
            <th>说明</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="row in CONFIG_ROWS"
            :key="row.env"
          >
            <td class="mono">
              {{ row.env }}
            </td>
            <td class="mono af-dim">
              {{ row.def }}
            </td>
            <td style="font-size: 12px">
              {{ row.desc }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>