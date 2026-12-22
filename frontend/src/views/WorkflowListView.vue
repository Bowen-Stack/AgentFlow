<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { workflowApi } from '@/api'
import { ApiError } from '@/api/http'
import { formatInstant } from '@/utils/instant'
import type { WorkflowDefinitionDto } from '@/types/api'
import { canEditRole, currentSpaceRole, isViewerRole } from '@/utils/roles'

const router = useRouter()
const role = computed(() => currentSpaceRole())
const isViewer = computed(() => isViewerRole(role.value))
const canEdit = computed(() => canEditRole(role.value))
const items = ref<WorkflowDefinitionDto[]>([])
const keyword = ref('')
const status = ref('')
const nextCursor = ref<string | null>(null)
const loading = ref(false)
const error = ref<string | null>(null)
const creating = ref(false)
const newName = ref('')
const selectedId = ref<string | null>(null)

const publishedCount = computed(() => items.value.filter((i) => i.status === 'PUBLISHED').length)
const draftCount = computed(() => items.value.filter((i) => i.status === 'DRAFT').length)

const statusLabel: Record<WorkflowDefinitionDto['status'], string> = {
  PUBLISHED: '已发布',
  DRAFT: '草稿',
  ARCHIVED: '已归档',
}
const statusClass: Record<WorkflowDefinitionDto['status'], string> = {
  PUBLISHED: 'af-status--running',
  DRAFT: 'af-status--pending',
  ARCHIVED: '',
}

async function load(reset = true) {
  loading.value = true
  error.value = null
  try {
    const page = await workflowApi.list({
      status: status.value || undefined,
      keyword: keyword.value || undefined,
      cursor: reset ? undefined : (nextCursor.value ?? undefined),
    })
    items.value = reset ? page.items : [...items.value, ...page.items]
    nextCursor.value = page.nextCursor
  } catch (e) {
    error.value = e instanceof ApiError ? `${e.code}: ${e.message}` : '加载失败'
  } finally {
    loading.value = false
  }
}

async function create() {
  if (!canEdit.value) {
    error.value = '当前账号没有此操作权限：只读成员不能新建工作流'
    return
  }
  if (!newName.value.trim()) return
  creating.value = true
  try {
    const { id } = await workflowApi.create(newName.value.trim())
    void router.push({ name: 'editor', params: { id } })
  } catch (e) {
    error.value = e instanceof ApiError ? `${e.code}: ${e.message}` : '创建失败'
  } finally {
    creating.value = false
  }
}

onMounted(() => load())
</script>

<template>
  <div class="af-home">
    <div class="af-home__content">
      <div class="af-headrow">
        <div>
          <div class="af-dwg-no">DWG NO. AF-2206 / REV C · 装配图目录</div>
          <h1 class="af-h1">
            工作流装配图目录
          </h1>
          <p class="af-intro">
            把 Agent 编排成可审查、可重放的装配流程。每一张图纸标注节点依赖与用量耗时。
          </p>
        </div>
        <div
          v-if="canEdit"
          class="af-head-actions"
        >
          <span class="af-stamp">APPROVED FOR RUN</span>
          <div class="af-create">
            <input
              v-model="newName"
              class="af-input"
              placeholder="新图纸名称"
              @keyup.enter="create"
            >
            <button
              class="af-btn af-btn--primary"
              :disabled="creating || !newName.trim()"
              @click="create"
            >
              ⊕ 新建图纸
            </button>
          </div>
        </div>
        <span
          v-else-if="isViewer"
          class="af-faint"
          style="font-size: 12px"
        >只读成员可以查看工作流，新建与编辑需要编辑权限</span>
      </div>

      <div class="af-stat-strip">
        <div class="af-stat-strip__cell">
          <b>{{ items.length }}</b><span>登记总数</span>
        </div>
        <div class="af-stat-strip__cell">
          <b>{{ publishedCount }}</b><span>已发布</span>
        </div>
        <div class="af-stat-strip__cell">
          <b>{{ draftCount }}</b><span>草稿</span>
        </div>
      </div>

      <div class="af-filters">
        <input
          v-model="keyword"
          class="af-input af-search"
          placeholder="搜索名称或描述…"
          aria-label="搜索名称或描述"
          @keyup.enter="load()"
        >
        <select
          v-model="status"
          class="af-select"
          style="width: 140px"
          aria-label="按状态筛选工作流"
          @change="load()"
        >
          <option value="">
            全部状态
          </option>
          <option value="DRAFT">
            草稿
          </option>
          <option value="PUBLISHED">
            已发布
          </option>
          <option value="ARCHIVED">
            已归档
          </option>
        </select>
        <button
          class="af-btn"
          :disabled="loading"
          @click="load()"
        >
          查询
        </button>
        <span class="af-count">共 {{ items.length }} 条 · 按更新时间排序</span>
      </div>

      <div
        v-if="error"
        class="af-error-box"
        style="margin-bottom: 12px"
      >
        {{ error }}
      </div>

      <table class="af-table">
        <thead>
          <tr>
            <th style="width: 36%">
              部件 / 图纸名称
            </th>
            <th>状态</th>
            <th>版本</th>
            <th>更新时间</th>
            <th style="width: 190px">
              操作
            </th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="wf in items"
            :key="wf.id"
            :class="{ 'af-row--sel': selectedId === wf.id }"
            @click="selectedId = wf.id"
          >
            <td>
              <span
                class="af-dot"
                :class="{ 'af-dot--filled': selectedId === wf.id }"
              />
              <span class="af-part-no">{{ String(items.indexOf(wf) + 1).padStart(2, '0') }}</span>
              <router-link
                :to="{ name: 'editor', params: { id: wf.id } }"
                class="af-name"
              >{{ wf.name }}</router-link>
              <span class="af-id">{{ wf.id }}</span>
              <div
                v-if="wf.description"
                class="af-faint af-desc"
              >
                {{ wf.description }}
              </div>
            </td>
            <td>
              <span
                class="af-status"
                :class="statusClass[wf.status]"
              >{{ statusLabel[wf.status] }}</span>
            </td>
            <td class="mono af-dim">
              {{ wf.currentVersionId ? '已发布' : '草稿' }}
            </td>
            <td class="mono af-dim">
              {{ formatInstant(wf.updatedAt) }}
            </td>
            <td @click.stop>
              <router-link :to="{ name: 'editor', params: { id: wf.id } }">
                <button class="af-btn af-btn--sm">画布</button>
              </router-link>
              <router-link :to="{ name: 'versions', params: { id: wf.id } }">
                <button
                  class="af-btn af-btn--sm"
                  style="margin-left: 6px"
                >版本</button>
              </router-link>
              <router-link :to="{ name: 'executions', query: { definitionId: wf.id } }">
                <button
                  class="af-btn af-btn--sm"
                  style="margin-left: 6px"
                >执行</button>
              </router-link>
            </td>
          </tr>
          <tr v-if="!items.length && !loading">
            <td
              colspan="5"
              class="af-empty"
            >
              <template v-if="keyword || status">
                没有符合当前筛选条件的工作流。
                <button
                  class="af-btn af-btn--sm"
                  @click="keyword = ''; status = ''; load()"
                >
                  清空筛选
                </button>
              </template>
              <template v-else-if="canEdit">
                还没有图纸，点击右上角「⊕ 新建图纸」开始。
              </template>
              <template v-else>
                还没有工作流；只读成员可以查看，新建需要编辑权限。
              </template>
            </td>
          </tr>
        </tbody>
      </table>

      <div class="af-leaffoot">
        <span>SHEET 01 / 装配图目录 · 最近同步 {{ formatInstant(new Date().toISOString()) }}</span>
        <button
          v-if="nextCursor"
          class="af-btn af-btn--sm"
          :disabled="loading"
          @click="load(false)"
        >
          加载更多 ›
        </button>
      </div>
    </div>

    <aside class="af-margin">
      <div class="af-mhead">
        01 / 目录
      </div>
      <p class="af-mnote">
        全部图纸按更新时间排序；选中行以青色角标标记。查询、新建与发布都从这里进入。
      </p>
      <div class="af-mhead">
        02 / 视图
      </div>
      <p class="af-mnote">
        表格视图之外，进入装配画布可查看节点依赖与子图分页（图纸下层展开）。
      </p>
      <div class="af-mhead">
        03 / 图例
      </div>
      <div class="af-legend">
        <div>
          <span
            class="af-sw"
            style="background: var(--af-run)"
          />已发布 · 可执行
        </div>
        <div>
          <span
            class="af-sw"
            style="background: var(--af-primary)"
          />草稿 · 编辑中
        </div>
        <div>
          <span
            class="af-sw"
            style="background: var(--af-neutral)"
          />已归档 · 只读
        </div>
      </div>
    </aside>
  </div>
</template>

<style scoped>
.af-home {
  display: grid;
  grid-template-columns: 1fr 200px;
  gap: 0;
  min-height: 100%;
}

.af-home__content {
  padding-right: 36px;
  display: flex;
  flex-direction: column;
}

.af-headrow {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 20px;
}

.af-dwg-no {
  font-family: var(--af-mono);
  font-size: 11px;
  letter-spacing: 0.06em;
  color: var(--af-text-faint);
  margin-bottom: 6px;
}

.af-h1 {
  font-size: 34px;
  line-height: 1.05;
  letter-spacing: 0.02em;
  margin: 0;
}

.af-intro {
  font-size: 14px;
  color: var(--af-text-dim);
  margin: 8px 0 0;
  max-width: 62ch;
}

.af-head-actions {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 10px;
}

.af-stamp {
  font-family: var(--af-mono);
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.12em;
  color: var(--af-accent);
  border: 1.5px solid var(--af-accent);
  padding: 4px 11px;
  transform: rotate(-2deg);
  opacity: 0.9;
}

.af-create {
  display: flex;
  gap: 10px;
  align-items: center;
}

.af-create .af-input {
  width: 200px;
}

.af-stat-strip {
  margin: 24px 0 20px;
}

.af-filters {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}

.af-search {
  max-width: 260px;
  font-family: var(--af-mono);
  font-size: 12px;
}

.af-count {
  margin-left: auto;
  font-family: var(--af-mono);
  font-size: 11px;
  color: var(--af-text-faint);
}

.af-dot {
  display: inline-block;
  width: 9px;
  height: 9px;
  border: 1.5px solid var(--af-accent);
  transform: rotate(45deg);
  margin-right: 12px;
  vertical-align: 0;
}

.af-dot--filled {
  background: var(--af-accent);
}

.af-part-no {
  font-family: var(--af-mono);
  font-size: 10px;
  color: var(--af-bg);
  background: var(--af-primary);
  padding: 1px 5px;
  margin-right: 9px;
  vertical-align: 1px;
}

.af-name {
  font-weight: 600;
  color: var(--af-text);
}

.af-id {
  font-family: var(--af-mono);
  font-size: 11px;
  color: var(--af-text-faint);
  display: block;
  margin-top: 2px;
}

.af-desc {
  font-size: 11px;
  margin-top: 2px;
}

.af-row--sel td {
  background: var(--af-tint-primary);
}

.af-empty {
  text-align: center;
  padding: 28px;
  color: var(--af-text-faint);
  font-style: italic;
}

.af-leaffoot {
  display: flex;
  align-items: center;
  margin-top: 16px;
  font-family: var(--af-mono);
  font-size: 11px;
  color: var(--af-text-faint);
}

.af-leaffoot .af-btn {
  margin-left: auto;
}

.af-legend {
  font-size: 12px;
  line-height: 2;
  color: var(--af-text-dim);
}

.af-sw {
  display: inline-block;
  width: 9px;
  height: 9px;
  border-radius: 50%;
  margin-right: 8px;
  vertical-align: -1px;
}

@media (max-width: 1024px) {
  .af-home {
    grid-template-columns: 1fr;
  }

  .af-margin {
    display: none;
  }

  .af-home__content {
    padding-right: 0;
  }
}
</style>
