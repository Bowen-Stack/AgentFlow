<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { authApi } from '@/api'
import { ApiError } from '@/api/http'
import { describeError, errorText } from '@/api/errors'
import { useAuthStore } from '@/stores/auth'
import { downloadJsonFile } from '@/utils/download'

defineOptions({ name: 'AccountSettingsDialog' })

const emit = defineEmits<{ close: [] }>()

const auth = useAuthStore()
const router = useRouter()

const exporting = ref(false)
const deleting = ref(false)
const confirmed = ref(false)
const confirmStep = ref(false)
const notice = ref<string | null>(null)
const exportError = ref<string | null>(null)
const deleteError = ref<string | null>(null)
const deleteDetail = ref<string | null>(null)

const email = computed(() => auth.user?.email ?? '')
const displayName = computed(() => auth.user?.displayName ?? '')

async function exportData(): Promise<void> {
  if (exporting.value) return
  exporting.value = true
  exportError.value = null
  notice.value = null
  try {
    const data = await authApi.exportAccount()
    const date = (typeof data.exportedAt === 'string' ? data.exportedAt : new Date().toISOString()).slice(0, 10)
    downloadJsonFile(`agentflow-account-export-${date}.json`, data)
    notice.value = '已生成数据导出文件并开始下载（JSON）'
  } catch (e) {
    exportError.value = errorText(e)
  } finally {
    exporting.value = false
  }
}

/** 把后端 409 的具体原因翻译成可读的中文；未知原因保留原始 detail。 */
function describeDeleteConflict(e: ApiError): { text: string; detail: string | null } {
  const raw = e.message?.trim() ?? ''
  const spaceOnly = raw.match(/only administrator of space '([^']+)'/i)
  const owned = raw.match(/you own (\d+) resource\(s\) in space '([^']+)'/i)
  if (/only platform administrator/i.test(raw)) {
    return {
      text: '无法注销：当前账号是平台唯一的管理员。请先任命另一位平台管理员后再试。',
      detail: raw || null,
    }
  }
  if (spaceOnly) {
    return {
      text: `无法注销：你是空间「${spaceOnly[1]}」唯一的管理员。请先转让所有权或添加另一位管理员。`,
      detail: raw || null,
    }
  }
  if (owned) {
    return {
      text: `无法注销：你在空间「${owned[2]}」拥有 ${owned[1]} 项资源，但该空间没有其他管理员可以接收。请先为该空间添加管理员。`,
      detail: raw || null,
    }
  }
  const described = describeError(e)
  return {
    text: described.hint ? `${described.text}，${described.hint}` : described.text,
    detail: described.detail,
  }
}

async function deleteAccount(): Promise<void> {
  if (deleting.value) return
  deleting.value = true
  deleteError.value = null
  deleteDetail.value = null
  notice.value = null
  try {
    const result = await authApi.deleteAccount()
    auth.markAccountDeleted()
    emit('close')
    const moved = result?.resourcesTransferred
    const suffix = typeof moved === 'number' && moved > 0 ? `（已转移 ${moved} 项资源）` : ''
    if (typeof window !== 'undefined' && window.sessionStorage) {
      try {
        window.sessionStorage.setItem('af.account.deleted', `账号已注销${suffix}`)
      } catch {
        // 无存储环境忽略
      }
    }
    void router.push({ name: 'login' })
  } catch (e) {
    if (e instanceof ApiError && (e.status === 409 || e.code === 'COM-CONFLICT-001')) {
      const described = describeDeleteConflict(e)
      deleteError.value = described.text
      deleteDetail.value = described.detail
    } else {
      deleteError.value = errorText(e)
      deleteDetail.value = describeError(e).detail
    }
  } finally {
    deleting.value = false
  }
}
</script>

<template>
  <div
    class="af-modal-backdrop"
    @click.self="emit('close')"
  >
    <div
      class="af-panel af-modal af-account"
      role="dialog"
      aria-label="账户设置"
    >
      <div class="af-account__head">
        <div
          class="af-page-title"
          style="margin: 0"
        >
          账户设置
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

      <div
        v-if="notice"
        class="af-panel"
        style="margin: 10px 0 0; padding: 8px 10px; border-color: var(--af-accent-border)"
      >
        <span class="af-accent">{{ notice }}</span>
      </div>

      <div class="af-account__section">
        <div
          class="af-label"
          style="margin-top: 0"
        >
          当前账号
        </div>
        <div class="mono">
          {{ email || '—' }}
        </div>
        <div
          v-if="displayName"
          class="af-faint"
          style="font-size: 12px"
        >
          {{ displayName }}
        </div>
      </div>

      <div class="af-account__section">
        <div
          class="af-label"
          style="margin-top: 0"
        >
          导出我的数据
        </div>
        <p class="af-account__hint">
          导出你创建或触发的数据为 JSON 文件：账号与成员关系、工作流草稿与版本、执行记录、触发器、知识库与文档、评测数据集与运行、试跑用量与审计事件。
        </p>
        <div
          v-if="exportError"
          class="af-error-box"
          style="margin-bottom: 8px"
        >
          {{ exportError }}
        </div>
        <button
          class="af-btn af-btn--sm af-btn--primary"
          :disabled="exporting"
          @click="exportData"
        >
          {{ exporting ? '正在导出…' : '导出我的数据' }}
        </button>
      </div>

      <div class="af-account__section af-account__danger">
        <div
          class="af-label"
          style="margin-top: 0"
        >
          注销账号
        </div>
        <ul class="af-account__consequences">
          <li>账号会立即停用且<strong>无法恢复</strong>，所有刷新令牌与当前登录会话都会失效。</li>
          <li>你创建的工作流、版本、触发器、知识库、评测、连接器与未使用的邀请码会转移给同空间的其他管理员（OWNER / ADMIN）。</li>
          <li>执行记录与审计记录作为历史事实保留原操作人，不会转移。</li>
          <li>如果你是该空间唯一的管理员，或平台唯一的管理员，注销会被拒绝并提示原因，需要先添加管理员或转让所有权。</li>
        </ul>
        <div
          v-if="deleteError"
          class="af-error-box"
          style="margin: 8px 0"
        >
          <div>{{ deleteError }}</div>
          <div
            v-if="deleteDetail"
            class="af-faint"
            style="margin-top: 4px; font-size: 11px; line-height: 1.6"
          >
            后端说明：{{ deleteDetail }}
          </div>
        </div>

        <template v-if="!confirmStep">
          <label class="af-account__ack">
            <input
              v-model="confirmed"
              type="checkbox"
              :disabled="deleting"
            >
            我已阅读并理解以上后果
          </label>
          <button
            class="af-btn af-btn--sm af-btn--danger"
            :disabled="deleting || !confirmed"
            @click="confirmStep = true"
          >
            注销账号…
          </button>
        </template>
        <div
          v-else
          class="af-panel af-account__confirm"
          role="alert"
        >
          <strong>再次确认：注销账号「{{ email }}」？</strong>
          <p
            class="af-account__hint"
            style="margin: 4px 0 8px"
          >
            此操作立即生效且无法撤销。你的资源将按上述规则转移给同空间的其他管理员。
          </p>
          <div style="display: flex; gap: 8px; justify-content: flex-end">
            <button
              class="af-btn af-btn--sm"
              :disabled="deleting"
              @click="confirmStep = false"
            >
              返回
            </button>
            <button
              class="af-btn af-btn--sm af-btn--danger"
              :disabled="deleting"
              @click="deleteAccount"
            >
              {{ deleting ? '正在注销…' : '确认注销账号' }}
            </button>
          </div>
        </div>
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

.af-account {
  width: 560px;
  max-width: calc(100vw - 32px);
  max-height: 88vh;
  overflow: auto;
  padding: 18px;
}

.af-account__head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.af-account__section {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--af-border);
}

.af-account__hint {
  margin: 4px 0 8px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--af-text-dim);
}

.af-account__danger {
  border-top-color: var(--af-danger);
}

.af-account__consequences {
  margin: 4px 0 10px;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.8;
  color: var(--af-text-dim);
}

.af-account__ack {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 8px;
  font-size: 12px;
  cursor: pointer;
}

.af-account__confirm {
  padding: 10px;
  border-color: var(--af-danger);
}
</style>