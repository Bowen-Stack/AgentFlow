<script setup lang="ts">
import { computed, ref } from 'vue'
import type { VariableSpec } from '@/dsl/types'

/** 变量 / 上游节点输出引用选择器。
 * 模板字段插入 `{{ vars.x }}`；表达式字段（condition.when / loop.itemsExpression）插入裸表达式 `vars.x`。 */

defineOptions({ name: 'RefPicker' })

interface UpstreamNode {
  key: string
  type: string
  label?: string
}

const props = withDefaults(
  defineProps<{
    variables?: Record<string, VariableSpec>
    upstream?: UpstreamNode[]
    /** true 时插入裸表达式（不包 {{ }}）。 */
    expression?: boolean
    label?: string
  }>(),
  { variables: () => ({}), upstream: () => [], expression: false, label: '插入引用' },
)

const emit = defineEmits<{ pick: [text: string] }>()

const details = ref<HTMLDetailsElement | null>(null)

const variableItems = computed(() =>
  Object.entries(props.variables).map(([name, spec]) => ({
    name,
    type: spec.type,
    required: spec.required === true,
  })),
)

/** 不同节点输出结构不同，按类型给出常用引用路径。 */
function outputPaths(type: string): string[] {
  if (type === 'retrieval') return ['output.text', 'output.results', 'output.citations']
  if (type === 'llm') return ['output.text', 'output.parsed']
  if (type === 'condition') return ['output.branch']
  if (type === 'transform') return ['output']
  return ['output.text', 'output']
}

const upstreamItems = computed(() =>
  props.upstream.map((node) => ({
    ...node,
    refs: outputPaths(node.type).map((path) => `nodes.${node.key}.${path}`),
  })),
)

const hasOptions = computed(() => variableItems.value.length > 0 || upstreamItems.value.length > 0)

function formatRef(value: string): string {
  return props.expression ? value : `{{ ${value} }}`
}

function choose(value: string): void {
  emit('pick', formatRef(value))
  if (details.value) details.value.open = false
}

const hintText = computed(() =>
  props.expression
    ? '表达式字段插入裸引用，插入到当前输入末尾'
    : '模板字段自动包双花括号，插入到当前输入末尾',
)
</script>

<template>
  <details
    ref="details"
    class="af-refpick"
  >
    <summary
      class="af-refpick__toggle"
      :title="hasOptions ? '插入变量或上游节点输出引用' : '当前没有可引用的变量或上游节点'"
      @click="(e) => { if (!hasOptions) e.preventDefault() }"
    >
      {{ label }}
    </summary>
    <div
      v-if="hasOptions"
      class="af-refpick__menu"
      role="menu"
    >
      <template v-if="variableItems.length">
        <div class="af-refpick__group">
          变量
        </div>
        <button
          v-for="v in variableItems"
          :key="`var-${v.name}`"
          type="button"
          class="af-refpick__item"
          role="menuitem"
          :title="`${v.type}${v.required ? ' · 必填' : ''}`"
          @click="choose(`vars.${v.name}`)"
        >
          <span class="mono">{{ formatRef(`vars.${v.name}`) }}</span>
          <span class="af-faint">{{ v.type }}{{ v.required ? ' · 必填' : '' }}</span>
        </button>
      </template>
      <template v-if="upstreamItems.length">
        <div class="af-refpick__group">
          上游节点输出
        </div>
        <template
          v-for="node in upstreamItems"
          :key="`node-${node.key}`"
        >
          <div class="af-refpick__node mono">
            {{ node.key }} · {{ node.type }}{{ node.label ? `（${node.label}）` : '' }}
          </div>
          <button
            v-for="itemRef in node.refs"
            :key="itemRef"
            type="button"
            class="af-refpick__item"
            role="menuitem"
            @click="choose(itemRef)"
          >
            <span class="mono">{{ formatRef(itemRef) }}</span>
          </button>
        </template>
      </template>
      <div class="af-refpick__hint">
        {{ hintText }}
      </div>
    </div>
  </details>
</template>

<style scoped>
.af-refpick {
  position: relative;
}

.af-refpick__toggle {
  list-style: none;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  padding: 1px 6px;
  font-size: 11px;
  color: var(--af-accent);
  background: var(--af-panel);
  border: 1px solid var(--af-accent-border);
  border-radius: var(--af-radius-sm);
  user-select: none;
}

.af-refpick__toggle::-webkit-details-marker {
  display: none;
}

.af-refpick__toggle:hover {
  background: var(--af-accent-dim);
}

.af-refpick__menu {
  position: absolute;
  right: 0;
  top: calc(100% + 4px);
  z-index: 12;
  width: 280px;
  max-height: 280px;
  overflow: auto;
  padding: 6px;
  background: var(--af-panel);
  border: 1px solid var(--af-border-strong);
  border-radius: var(--af-radius);
  box-shadow: var(--af-shadow);
}

.af-refpick__group {
  padding: 4px 6px;
  font-size: 10px;
  letter-spacing: 0.08em;
  color: var(--af-text-faint);
  text-transform: uppercase;
}

.af-refpick__node {
  padding: 3px 6px;
  font-size: 11px;
  color: var(--af-text-dim);
}

.af-refpick__item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  padding: 4px 6px;
  background: transparent;
  border: none;
  border-radius: var(--af-radius-sm);
  color: var(--af-text);
  font-size: 11.5px;
  text-align: left;
  cursor: pointer;
}

.af-refpick__item:hover {
  background: var(--af-raised);
}

.af-refpick__hint {
  margin-top: 4px;
  padding: 4px 6px;
  border-top: 1px solid var(--af-border);
  font-size: 10.5px;
  color: var(--af-text-faint);
}
</style>