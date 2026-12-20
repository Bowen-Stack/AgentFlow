import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import type { VariableSpec } from '@/dsl/types'
import VariablesPanel from '@/components/canvas/VariablesPanel.vue'

function vars(count: number): Record<string, VariableSpec> {
  return Object.fromEntries(
    Array.from({ length: count }, (_, i) => [`v${i}`, { type: 'string', required: true }]),
  )
}

const expandedOf = (wrapper: ReturnType<typeof mount>) =>
  wrapper.find('.af-vars__head').attributes('aria-expanded')

describe('变量面板折叠', () => {
  it('变量很少时默认展开', () => {
    const wrapper = mount(VariablesPanel, { props: { variables: vars(3) } })
    expect(expandedOf(wrapper)).toBe('true')
    expect(wrapper.find('.af-vars__row').isVisible()).toBe(true)
  })

  it('DSL 异步到达后超过 6 个变量会自动折叠（画布先挂载、数据后到）', async () => {
    const wrapper = mount(VariablesPanel, { props: { variables: {} } })
    expect(expandedOf(wrapper)).toBe('true')
    await wrapper.setProps({ variables: vars(7) })
    expect(expandedOf(wrapper)).toBe('false')
    expect(wrapper.find('.af-vars__list').isVisible()).toBe(false)
  })

  it('用户手动展开后，变量数再变化也不再被自动折叠', async () => {
    const wrapper = mount(VariablesPanel, { props: { variables: {} } })
    await wrapper.setProps({ variables: vars(7) })
    expect(expandedOf(wrapper)).toBe('false')
    await wrapper.find('.af-vars__head').trigger('click')
    expect(expandedOf(wrapper)).toBe('true')
    await wrapper.setProps({ variables: vars(9) })
    expect(expandedOf(wrapper)).toBe('true')
  })
})

describe('变量面板：默认值与说明', () => {
  const variables: Record<string, VariableSpec> = {
    question: { type: 'string', required: true },
    count: { type: 'integer' },
    flag: { type: 'boolean' },
    config: { type: 'object' },
  }

  function mountPanel() {
    return mount(VariablesPanel, { props: { variables } })
  }

  function emitted(wrapper: ReturnType<typeof mountPanel>): Record<string, VariableSpec> {
    return (wrapper.emitted('update')?.at(-1)?.[0] ?? {}) as Record<string, VariableSpec>
  }

  it('可编辑变量说明，清空后移除 description', async () => {
    const wrapper = mountPanel()
    const desc = wrapper.find('input[aria-label="变量 question 的说明"]')
    await desc.setValue('用户的问题原文')
    expect(emitted(wrapper).question.description).toBe('用户的问题原文')
    await wrapper.setProps({ variables: emitted(wrapper) })
    await wrapper.find('input[aria-label="变量 question 的说明"]').setValue('')
    expect('description' in emitted(wrapper).question).toBe(false)
  })

  it('字符串默认值原样保存，整数默认值做数字校验', async () => {
    const wrapper = mountPanel()
    await wrapper.find('input[aria-label="变量 question 的默认值"]').setValue('你好')
    expect(emitted(wrapper).question.default).toBe('你好')

    await wrapper.find('input[aria-label="变量 count 的默认值"]').setValue('3')
    expect(emitted(wrapper).count.default).toBe(3)

    await wrapper.find('input[aria-label="变量 count 的默认值"]').setValue('3.5')
    expect(wrapper.text()).toContain('默认值需要是整数')
  })

  it('布尔默认值用下拉选择 true / false / 未设置', async () => {
    const wrapper = mountPanel()
    const select = wrapper.find('select[aria-label="变量 flag 的默认值"]')
    await select.setValue('true')
    expect(emitted(wrapper).flag.default).toBe(true)
    await select.setValue('false')
    expect(emitted(wrapper).flag.default).toBe(false)
  })

  it('对象默认值必须是合法 JSON 对象，非法输入不写回', async () => {
    const wrapper = mountPanel()
    const input = wrapper.find('input[aria-label="变量 config 的默认值"]')
    await input.setValue('{"a":1}')
    expect(emitted(wrapper).config.default).toEqual({ a: 1 })
    await input.setValue('[1,2]')
    expect(wrapper.text()).toContain('默认值需要是 JSON 对象')
    await input.setValue('{bad')
    expect(wrapper.text()).toContain('JSON 解析失败')
  })

  it('切换变量类型会清掉旧默认值', async () => {
    const wrapper = mount(VariablesPanel, {
      props: { variables: { answer: { type: 'string', default: 'x' } } },
    })
    await wrapper.find('.af-vars__row select').setValue('number')
    const next = emitted(wrapper).answer
    expect(next.type).toBe('number')
    expect('default' in next).toBe(false)
  })
})
