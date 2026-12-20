<script setup lang="ts">
import { ref, watch } from 'vue'
import type { VariableSpec } from '@/dsl/types'

defineOptions({ name: 'VariablesPanel' })

const props = defineProps<{ variables: Record<string, VariableSpec> }>()

const emit = defineEmits<{
  update: [variables: Record<string, VariableSpec>]
}>()

const TYPES: VariableSpec['type'][] = ['string', 'number', 'integer', 'boolean', 'object', 'array']
const defaultErrors = ref<Record<number, string>>({})

// 变量多的时候这块面板会把画布挤成一条缝（8 个变量就能吃掉半屏），给一个折叠开关。
// 折叠状态只影响本页视图，没有落盘需求。
//
// 不能在 setup 里按当前变量数一次性定值：画布先挂载、DSL 后到，那一拍还是 0 个变量，
// 等 7 个变量渲染进来面板仍是展开的。改成跟着数量走，用户手动点过就尊重用户的选择。
const collapsed = ref(false)
let userToggled = false
watch(
  () => Object.keys(props.variables).length,
  (count) => {
    if (!userToggled && count > 6) collapsed.value = true
  },
  { immediate: true },
)

function toggle(): void {
  userToggled = true
  collapsed.value = !collapsed.value
}

function entries(): [string, VariableSpec][] {
  return Object.entries(props.variables)
}

function updateName(index: number, name: string): void {
  const list = entries()
  const [, spec] = list[index]
  list.splice(index, 1)
  const next = Object.fromEntries(list)
  if (name && !(name in next)) next[name] = spec
  emit('update', next)
}

function updateSpec(index: number, patch: Partial<VariableSpec>): void {
  const list = entries()
  list[index][1] = { ...list[index][1], ...patch }
  emit('update', Object.fromEntries(list))
}

function replaceSpec(index: number, spec: VariableSpec): void {
  const list = entries()
  list[index][1] = spec
  emit('update', Object.fromEntries(list))
}

function setType(index: number, type: VariableSpec['type']): void {
  const spec = entries()[index][1]
  if (!spec) return
  const next: VariableSpec = { ...spec, type }
  // 类型变化后旧默认值可能不再合法，直接清掉避免保存时被拒
  delete next.default
  defaultErrors.value = { ...defaultErrors.value, [index]: '' }
  replaceSpec(index, next)
}

function defaultText(spec: VariableSpec): string {
  if (spec.default === undefined || spec.default === null) return ''
  if (typeof spec.default === 'object') return JSON.stringify(spec.default)
  return String(spec.default)
}

function booleanDefault(spec: VariableSpec): string {
  if (spec.default === true) return 'true'
  if (spec.default === false) return 'false'
  return ''
}

function setDescription(index: number, value: string): void {
  const spec = entries()[index][1]
  if (!spec) return
  const next: VariableSpec = { ...spec }
  if (value.trim()) next.description = value
  else delete next.description
  replaceSpec(index, next)
}

function setDefault(index: number, raw: string): void {
  const spec = entries()[index][1]
  if (!spec) return
  const next: VariableSpec = { ...spec }
  const text = raw.trim()
  if (!text) {
    delete next.default
    defaultErrors.value = { ...defaultErrors.value, [index]: '' }
    replaceSpec(index, next)
    return
  }
  if (spec.type === 'string') {
    next.default = raw
  } else if (spec.type === 'number' || spec.type === 'integer') {
    const num = Number(text)
    if (!Number.isFinite(num) || (spec.type === 'integer' && !Number.isInteger(num))) {
      defaultErrors.value = {
        ...defaultErrors.value,
        [index]: spec.type === 'integer' ? '默认值需要是整数' : '默认值需要是数字',
      }
      return
    }
    next.default = num
  } else if (spec.type === 'boolean') {
    next.default = text === 'true'
  } else {
    try {
      const parsed = JSON.parse(text) as unknown
      const ok = spec.type === 'array' ? Array.isArray(parsed) : Boolean(parsed) && typeof parsed === 'object' && !Array.isArray(parsed)
      if (!ok) {
        defaultErrors.value = {
          ...defaultErrors.value,
          [index]: spec.type === 'array' ? '默认值需要是 JSON 数组' : '默认值需要是 JSON 对象',
        }
        return
      }
      next.default = parsed
    } catch {
      defaultErrors.value = {
        ...defaultErrors.value,
        [index]: 'JSON 解析失败，默认值未保存',
      }
      return
    }
  }
  defaultErrors.value = { ...defaultErrors.value, [index]: '' }
  replaceSpec(index, next)
}

function add(): void {
  let i = entries().length + 1
  while (`var${i}` in props.variables) i++
  emit('update', { ...props.variables, [`var${i}`]: { type: 'string', required: true } })
}

function remove(index: number): void {
  const list = entries()
  list.splice(index, 1)
  emit('update', Object.fromEntries(list))
}
</script>

<template>
  <div class="af-vars">
    <button
      class="af-vars__head"
      type="button"
      :aria-expanded="!collapsed"
      @click="toggle"
    >
      <span class="af-label">变量（variables）· {{ entries().length }}</span>
      <span class="af-faint">{{ collapsed ? '展开' : '收起' }}</span>
    </button>
    <div
      v-show="!collapsed"
      class="af-vars__list"
    >
      <div
        v-for="([name, spec], i) in entries()"
        :key="i"
        class="af-vars__block"
      >
        <div class="af-vars__row">
          <input
            class="af-input mono"
            :value="name"
            placeholder="名称"
            @change="updateName(i, ($event.target as HTMLInputElement).value)"
          >
          <select
            class="af-select"
            :value="spec.type"
            @change="setType(i, ($event.target as HTMLSelectElement).value as VariableSpec['type'])"
          >
            <option
              v-for="t in TYPES"
              :key="t"
              :value="t"
            >
              {{ t }}
            </option>
          </select>
          <label
            class="af-faint"
            style="display: flex; gap: 3px; align-items: center; font-size: 11px"
          >
            <input
              type="checkbox"
              :checked="spec.required ?? false"
              @change="updateSpec(i, { required: ($event.target as HTMLInputElement).checked })"
            >
            必填
          </label>
          <label
            class="af-faint"
            style="display: flex; gap: 3px; align-items: center; font-size: 11px"
            title="标记为 PII 变量，强制双层脱敏"
          >
            <input
              type="checkbox"
              :checked="spec.pii ?? false"
              @change="updateSpec(i, { pii: ($event.target as HTMLInputElement).checked })"
            >
            PII
          </label>
          <button
            class="af-btn af-btn--sm"
            @click="remove(i)"
          >
            ×
          </button>
        </div>
        <div class="af-vars__meta">
          <input
            class="af-input"
            :value="spec.description ?? ''"
            placeholder="说明（可选）"
            :aria-label="`变量 ${name} 的说明`"
            @input="setDescription(i, ($event.target as HTMLInputElement).value)"
          >
          <label class="af-faint af-vars__default-label">默认值</label>
          <select
            v-if="spec.type === 'boolean'"
            class="af-select"
            :value="booleanDefault(spec)"
            :aria-label="`变量 ${name} 的默认值`"
            @change="setDefault(i, ($event.target as HTMLSelectElement).value)"
          >
            <option value="">
              未设置
            </option>
            <option value="true">
              true
            </option>
            <option value="false">
              false
            </option>
          </select>
          <input
            v-else
            class="af-input mono"
            :type="spec.type === 'number' || spec.type === 'integer' ? 'number' : 'text'"
            :value="defaultText(spec)"
            :placeholder="spec.type === 'object' || spec.type === 'array' ? 'JSON，例如 {\&quot;a\&quot;: 1}' : '未设置'"
            :aria-label="`变量 ${name} 的默认值`"
            @input="setDefault(i, ($event.target as HTMLInputElement).value)"
          >
        </div>
        <p
          v-if="defaultErrors[i]"
          class="af-danger"
          style="font-size: 11px; margin: 2px 0 4px"
        >
          {{ defaultErrors[i] }}
        </p>
      </div>
      <button
        class="af-btn af-btn--sm"
        style="margin-top: 6px"
        @click="add"
      >
        + 变量
      </button>
    </div>
  </div>
</template>

<style scoped>
.af-vars {
  padding: 12px;
  border-top: 1px solid var(--af-border);
  background: var(--af-panel);
}

.af-vars__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  padding: 0;
  border: 0;
  background: none;
  color: inherit;
  cursor: pointer;
  text-align: left;
}

.af-vars__head .af-label {
  margin: 0;
}

/* 变量多时最多占 180px，超出的滚动：画布才是这页的主角 */
.af-vars__list {
  max-height: 180px;
  overflow-y: auto;
  margin-top: 8px;
}

.af-vars__row {
  display: grid;
  grid-template-columns: 1fr 88px auto auto auto;
  gap: 6px;
  align-items: center;
  margin-bottom: 4px;
}

.af-vars__block {
  padding-bottom: 6px;
  margin-bottom: 6px;
  border-bottom: 1px dashed var(--af-border);
}

.af-vars__meta {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr);
  gap: 6px;
  align-items: center;
}

.af-vars__default-label {
  font-size: 11px;
  white-space: nowrap;
}
</style>
