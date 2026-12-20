import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { ApiError } from '@/api/http'
import type * as ApiModule from '@/api'
import CanvasEditorView from '@/views/CanvasEditorView.vue'

// 每个用例结束卸载挂载的画布：避免上一个用例的防抖保存定时器 / 键盘监听串到下一个用例
enableAutoUnmount(afterEach)

const mocks = vi.hoisted(() => ({
  detail: vi.fn(),
  saveDraft: vi.fn(),
  create: vi.fn(),
  freeze: vi.fn(),
  trigger: vi.fn(),
  push: vi.fn(),
  models: vi.fn(),
  connections: vi.fn(),
  workflowList: vi.fn(),
  leaveGuard: null as null | (() => boolean | Promise<boolean> | void),
  role: null as string | null,
  query: {} as Record<string, unknown>,
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    workflowApi: {
      ...actual.workflowApi,
      detail: mocks.detail,
      saveDraft: mocks.saveDraft,
      create: mocks.create,
      freeze: mocks.freeze,
      list: mocks.workflowList,
    },
    executionApi: { ...actual.executionApi, trigger: mocks.trigger },
    llmApi: { ...actual.llmApi, models: mocks.models },
    connectorApi: { ...actual.connectorApi, list: mocks.connections },
  }
})

vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({
    user: mocks.role
      ? { memberships: [{ tenantId: 's1', name: 'Space One', type: 'SPACE', role: mocks.role }] }
      : null,
    currentSpaceId: 's1',
  }),
}))

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: 'wf-1' }, query: mocks.query }),
  useRouter: () => ({
    push: mocks.push,
    beforeEach: (fn: () => boolean | Promise<boolean> | void) => {
      mocks.leaveGuard = fn
      return () => {}
    },
  }),
}))

// Vue Flow 依赖真实尺寸与坐标系统，jsdom 下不渲染；这里替身只保留事件契约，
// 让被测的是"选中 → 删除"这条交互逻辑本身。
vi.mock('@vue-flow/core', () => ({
  VueFlow: {
    name: 'VueFlow',
    props: [
      'nodes', 'edges', 'deleteKeyCode', 'fitViewOnInit', 'onlyRenderVisibleElements',
      'nodesDraggable', 'nodesConnectable', 'edgesUpdatable',
    ],
    emits: [
      'connect', 'nodeClick', 'edgeClick', 'paneClick', 'nodesInitialized',
      'update:nodes', 'update:edges', 'edgeUpdate', 'init', 'move',
      'nodeDragStart', 'nodeDragStop', 'selectionEnd', 'selectionDragStop',
    ],
    template: '<div class="flow-stub"><slot /></div>',
  },
  Handle: { name: 'Handle', template: '<span />' },
  Position: { Left: 'left', Right: 'right' },
}))

vi.mock('@vue-flow/background', () => ({
  Background: { name: 'Background', template: '<div />' },
}))

vi.mock('@vue-flow/controls', () => ({
  Controls: { name: 'Controls', template: '<div />' },
}))

const DSL = {
  dslVersion: '1.0',
  variables: { question: { type: 'string', required: true } },
  nodes: [
    { key: 'start', type: 'start', config: {} },
    {
      key: 'draft',
      type: 'llm',
      config: {
        provider: 'openai-compatible',
        model: 'deepseek-chat',
        promptTemplate: '{{ vars.question }}',
      },
    },
    { key: 'end', type: 'end', config: { resultMapping: { answer: '{{ vars.question }}' } } },
  ],
  edges: [
    { from: 'start', to: 'draft' },
    { from: 'draft', to: 'end' },
  ],
}

async function mountCanvas(arg: unknown = undefined) {
  const isDsl = arg !== null && typeof arg === 'object'
    && ('nodes' in (arg as Record<string, unknown>) || 'dslVersion' in (arg as Record<string, unknown>))
  const dsl = isDsl ? arg : DSL
  const definitionOverrides = isDsl ? {} : ((arg as Record<string, unknown> | undefined) ?? {})
  mocks.detail.mockResolvedValue({
    definition: {
      seq: 1,
      id: 'wf-1',
      name: 'demo',
      description: null,
      status: 'DRAFT',
      currentVersionId: null,
      draftDsl: JSON.stringify(dsl),
      draftChecksum: null,
      createdBy: 'u-editor',
      createdAt: '2026-01-01T00:00:00Z',
      updatedAt: '2026-01-01T00:00:00Z',
      ...definitionOverrides,
    },
    versions: [],
  })
  const wrapper = mount(CanvasEditorView)
  await flushPromises()
  return wrapper
}

const CONDITION_DSL = {
  dslVersion: '1.0',
  variables: {},
  nodes: [
    { key: 'start', type: 'start', config: {} },
    {
      key: 'gate',
      type: 'condition',
      config: { cases: [{ name: 'yes', when: 'True' }], elseBranch: 'default' },
    },
    { key: 'end', type: 'end', config: { resultMapping: { answer: 'ok' } } },
  ],
  edges: [{ from: 'start', to: 'gate' }],
}
function flow(wrapper: Awaited<ReturnType<typeof mountCanvas>>) {
  return wrapper.findComponent({ name: 'VueFlow' })
}

/** 通过「模板 → 确认替换」触发一次保存，避免 window 键盘监听在多个挂载实例间串扰。 */
async function triggerEditorSave(wrapper: Awaited<ReturnType<typeof mountCanvas>>) {
  const templateBtn = wrapper.findAll('button').find((b) => b.text() === '模板')
  await templateBtn!.trigger('click')
  await flushPromises()
  await wrapper.find('.af-modal').findAll('button')[0].trigger('click')
  await flushPromises()
  const confirm = wrapper.findAll('button').find((b) => b.text() === '确认替换')
  await confirm!.trigger('click')
  await flushPromises()
}

describe('画布交互', () => {
  beforeEach(() => {
    mocks.leaveGuard = null
    mocks.role = null
    mocks.query = {}
    mocks.workflowList.mockReset()
    mocks.workflowList.mockResolvedValue({ items: [], nextCursor: null })
    mocks.detail.mockReset()
    mocks.saveDraft.mockReset()
    mocks.saveDraft.mockResolvedValue({ ok: true, checksum: 'sum-draft' })
    mocks.create.mockReset()
    mocks.create.mockResolvedValue({ id: 'wf-copy' })
    mocks.freeze.mockReset()
    mocks.freeze.mockResolvedValue({ id: 'v-9', versionNo: 1, dslChecksum: 'sum-draft' })
    mocks.trigger.mockReset()
    mocks.trigger.mockResolvedValue({ executionId: 'ex-1' })
    mocks.connections.mockReset()
    mocks.connections.mockResolvedValue([
      {
        id: 'c-deepseek',
        tenantId: 'space-alpha',
        name: 'deepseek',
        type: 'LLM',
        authType: 'API_KEY',
        config: { models: ['deepseek-chat'], defaultModel: 'deepseek-chat' },
        enabled: true,
        hasCredential: true,
        inherited: false,
      },
      {
        id: 'c-tool',
        tenantId: 'space-alpha',
        name: 'crm',
        type: 'HTTP',
        authType: 'API_KEY',
        config: {},
        enabled: true,
        hasCredential: true,
        inherited: false,
      },
    ])
    mocks.models.mockReset()
    mocks.models.mockResolvedValue({
      configured: true,
      defaultModel: 'deepseek-chat',
      models: ['deepseek-chat', 'deepseek-reasoner'],
      error: null,
    })
  })

  it('点击连线后出现选中浮条，删除按钮可移除该连线', async () => {
    const wrapper = await mountCanvas()
    expect(wrapper.text()).not.toContain('连线')

    flow(wrapper).vm.$emit('edgeClick', { edge: { id: 'draft->end' } })
    await flushPromises()
    expect(wrapper.text()).toContain('连线 draft → end')

    const removeBtn = wrapper.findAll('button').find((b) => b.text() === '删除')
    expect(removeBtn).toBeTruthy()
    await removeBtn!.trigger('click')
    await flushPromises()

    const edges = flow(wrapper).props('edges') as { id: string }[]
    expect(edges.map((e) => e.id)).toEqual(['start->draft'])
    expect(wrapper.text()).not.toContain('连线')
  })

  it('选中连线后按 Delete 键删除', async () => {
    const wrapper = await mountCanvas()
    flow(wrapper).vm.$emit('edgeClick', { edge: { id: 'start->draft' } })
    await flushPromises()

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Delete' }))
    await flushPromises()

    const edges = flow(wrapper).props('edges') as { id: string }[]
    expect(edges.map((e) => e.id)).toEqual(['draft->end'])
  })

  it('删除节点会级联删掉它的进出连线', async () => {
    const wrapper = await mountCanvas()
    flow(wrapper).vm.$emit('nodeClick', { node: { id: 'draft' } })
    await flushPromises()
    expect(wrapper.text()).toContain('节点 draft')

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Delete' }))
    await flushPromises()

    const nodes = flow(wrapper).props('nodes') as { id: string }[]
    const edges = flow(wrapper).props('edges') as { id: string }[]
    expect(nodes.map((n) => n.id)).toEqual(['start', 'end'])
    expect(edges).toHaveLength(0)
  })

  it('在输入框里按 Delete 不会误删节点', async () => {
    const wrapper = await mountCanvas()
    flow(wrapper).vm.$emit('nodeClick', { node: { id: 'draft' } })
    await flushPromises()

    const input = wrapper.find('input')
    input.element.dispatchEvent(new KeyboardEvent('keydown', { key: 'Delete', bubbles: true }))
    await flushPromises()

    const nodes = flow(wrapper).props('nodes') as { id: string }[]
    expect(nodes.map((n) => n.id)).toEqual(['start', 'draft', 'end'])
  })

  it('从 condition 节点拉线必须先选分支，不能留下无标签出边', async () => {
    const wrapper = await mountCanvas(CONDITION_DSL)
    flow(wrapper).vm.$emit('connect', { source: 'gate', target: 'end' })
    await flushPromises()

    // 尚未选择分支时没有落边，先弹出分支选择
    let edges = flow(wrapper).props('edges') as { id: string; label?: string }[]
    expect(edges.map((e) => e.id)).toEqual(['start->gate'])
    expect(wrapper.text()).toContain('选择分支（必填）')

    const yes = wrapper.findAll('button').find((b) => b.text() === 'yes')
    expect(yes).toBeTruthy()
    await yes!.trigger('click')
    await flushPromises()

    edges = flow(wrapper).props('edges') as { id: string; label?: string }[]
    expect(edges.map((e) => e.id)).toEqual(['start->gate', 'gate->end#yes'])
    expect(edges.find((e) => e.id === 'gate->end#yes')?.label).toBe('yes')
  })

  it('已有的无标签分支连线在画布对象上带错误标记 class', async () => {
    const wrapper = await mountCanvas({
      ...CONDITION_DSL,
      edges: [
        { from: 'start', to: 'gate' },
        { from: 'gate', to: 'end' },
      ],
    })
    const edges = flow(wrapper).props('edges') as { id: string; class?: string }[]
    expect(edges.find((e) => e.id === 'gate->end')?.class).toBe('af-edge--invalid')
    expect(wrapper.text()).toContain('处校验问题')
  })

  it('已有 start 时节点面板禁用 start', async () => {
    const wrapper = await mountCanvas()
    const startBtn = wrapper
      .find('.af-palette')
      .findAll('button')
      .find((b) => b.find('.af-palette__type').text() === 'start')
    expect(startBtn?.attributes('disabled')).toBeDefined()
  })

  it('新建 llm 节点默认接真实 provider，并带上服务端默认模型', async () => {
    const wrapper = await mountCanvas()
    const llmBtn = wrapper
      .find('.af-palette')
      .findAll('button')
      .find((b) => b.find('.af-palette__type').text() === 'llm')
    await llmBtn!.trigger('click')
    await flushPromises()

    const nodes = flow(wrapper).props('nodes') as {
      id: string
      data: { config: { provider?: string; model?: string } }
    }[]
    const created = nodes.find((n) => n.id.startsWith('llm_'))
    expect(created?.data.config.provider).toBe('openai-compatible')
    expect(created?.data.config.model).toBe('deepseek-chat')
  })

  it('已有模型连接时，新建 llm 节点直接挂上它', async () => {
    const wrapper = await mountCanvas()
    const llmBtn = wrapper
      .find('.af-palette')
      .findAll('button')
      .find((b) => b.find('.af-palette__type').text() === 'llm')
    await llmBtn!.trigger('click')
    await flushPromises()

    const nodes = flow(wrapper).props('nodes') as {
      id: string
      data: { config: { connectionId?: string; model?: string } }
    }[]
    const created = nodes.find((n) => n.id.startsWith('llm_'))
    // HTTP 类型的连接不该出现在模型来源里，所以只会挂上 LLM 那一条
    expect(created?.data.config.connectionId).toBe('c-deepseek')
  })

  it('连接列表里只有 HTTP 连接时，llm 节点不带 connectionId', async () => {
    mocks.connections.mockResolvedValue([
      {
        id: 'c-tool',
        tenantId: 'space-alpha',
        name: 'crm',
        type: 'HTTP',
        authType: 'API_KEY',
        config: {},
        enabled: true,
        hasCredential: true,
        inherited: false,
      },
    ])
    const wrapper = await mountCanvas()
    const llmBtn = wrapper
      .find('.af-palette')
      .findAll('button')
      .find((b) => b.find('.af-palette__type').text() === 'llm')
    await llmBtn!.trigger('click')
    await flushPromises()

    const nodes = flow(wrapper).props('nodes') as {
      id: string
      data: { config: { connectionId?: string } }
    }[]
    const created = nodes.find((n) => n.id.startsWith('llm_'))
    expect(created?.data.config.connectionId).toBeUndefined()
  })

  /** 选中节点后从抽屉快速入口唤起向导；VueFlow 是替身，节点卡片不走这里。 */
  async function openModelHub(wrapper: Awaited<ReturnType<typeof mountCanvas>>) {
    flow(wrapper).vm.$emit('nodeClick', { node: { id: 'draft' } })
    await flushPromises()
    const quick = wrapper
      .findAll('button')
      .find((b) => b.text().includes('从常见模型快速接入'))
    expect(quick).toBeTruthy()
    await quick!.trigger('click')
    await flushPromises()
    return wrapper.findComponent({ name: 'ModelHub' })
  }

  it('抽屉里的快速入口能唤起模型清单', async () => {
    const wrapper = await mountCanvas()
    const hub = await openModelHub(wrapper)
    expect(hub.exists()).toBe(true)
    expect(wrapper.text()).toContain('选择模型')
    expect(wrapper.text()).toContain('混元 Hy4')
  })

  it('连接成功后把 connectionId / model 写回节点并关闭向导', async () => {
    const wrapper = await mountCanvas()
    const hub = await openModelHub(wrapper)
    hub.vm.$emit('connected', {
      ok: true,
      connectorId: 'c-hy4',
      name: '混元 Hy4 连接',
      model: 'hy4',
      models: ['hy4'],
    })
    await flushPromises()

    const nodes = flow(wrapper).props('nodes') as {
      id: string
      data: { config: Record<string, unknown> }
    }[]
    const draft = nodes.find((n) => n.id === 'draft')
    expect(draft?.data.config.connectionId).toBe('c-hy4')
    expect(draft?.data.config.model).toBe('hy4')
    expect(draft?.data.config.provider).toBe('openai-compatible')
    expect(wrapper.findComponent({ name: 'ModelHub' }).exists()).toBe(false)
    expect(wrapper.text()).toContain('已接入')
  })

  it('改用进程默认端点会清掉连接引用，仍走真实 provider', async () => {
    const wrapper = await mountCanvas()
    const hub = await openModelHub(wrapper)
    hub.vm.$emit('builtin')
    await flushPromises()

    const nodes = flow(wrapper).props('nodes') as {
      id: string
      data: { config: Record<string, unknown> }
    }[]
    const draft = nodes.find((n) => n.id === 'draft')
    expect(draft?.data.config.connectionId).toBeUndefined()
    expect(draft?.data.config.model).toBe('deepseek-chat')
    expect(draft?.data.config.provider).toBe('openai-compatible')
  })

  it('运行按当前草稿冻结版本并显式传 versionId，不跑旧的已发布版本', async () => {
    const wrapper = await mountCanvas()
    const open = wrapper.findAll('button').find((b) => b.text() === '运行')
    expect(open).toBeTruthy()
    await open!.trigger('click')
    await flushPromises()

    const confirm = wrapper.findAll('button').find((b) => b.text() === '触发执行')
    expect(confirm).toBeTruthy()
    // 必填项没填时按钮是禁用的：先按声明类型把问题填上
    const question = wrapper.find('.af-modal .af-input')
    await question.setValue('退款怎么申请')
    await confirm!.trigger('click')
    await flushPromises()

    expect(mocks.saveDraft).toHaveBeenCalledWith('wf-1', expect.objectContaining({ dslVersion: '1.0' }))
    expect(mocks.freeze).toHaveBeenCalledWith('wf-1')
    expect(mocks.trigger).toHaveBeenCalledWith(
      'wf-1',
      expect.objectContaining({ versionId: 'v-9', variables: { question: '退款怎么申请' } }),
    )
  })

  it('必填项为空时不触发执行，先提醒补齐', async () => {
    const wrapper = await mountCanvas()
    const open = wrapper.findAll('button').find((b) => b.text() === '运行')
    await open!.trigger('click')
    await flushPromises()

    const confirm = wrapper.findAll('button').find((b) => b.text() === '触发执行')
    expect(confirm!.attributes('disabled')).toBeDefined()
    await confirm!.trigger('click')
    await flushPromises()
    expect(mocks.trigger).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('还差必填项')
  })

  it('修改草稿后防抖期间顶栏显示有未保存修改，手动保存成功后才显示已保存', async () => {
    const wrapper = await mountCanvas()
    const llmBtn = wrapper
      .find('.af-palette')
      .findAll('button')
      .find((b) => b.find('.af-palette__type').text() === 'llm')
    await llmBtn!.trigger('click')
    await flushPromises()

    expect(wrapper.find('.af-topbar').text()).toContain('有未保存修改')
    expect(wrapper.find('.af-topbar').text()).not.toContain('已保存')
    expect(mocks.saveDraft).not.toHaveBeenCalled()

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 's', ctrlKey: true }))
    await flushPromises()
    // 之前用例挂载的画布仍监听 window（既有测试模式），只需确认本次保存已成功落盘
    expect(mocks.saveDraft).toHaveBeenCalled()
    expect(wrapper.find('.af-topbar').text()).toContain('已保存')
  })

  it('应用 DSL 源码会立即标记未保存并触发保存', async () => {
    const wrapper = await mountCanvas()
    const dslBtn = wrapper.findAll('button').find((b) => b.text() === 'DSL')
    await dslBtn!.trigger('click')
    await flushPromises()
    const textarea = wrapper.find('.af-source textarea')
    const edited = JSON.parse(String((textarea.element as HTMLTextAreaElement).value))
    edited.nodes[1].config.model = 'changed-model'
    await textarea.setValue(JSON.stringify(edited))
    const apply = wrapper.findAll('button').find((b) => b.text() === '应用')
    await apply!.trigger('click')
    await flushPromises()

    expect(mocks.saveDraft).toHaveBeenCalledTimes(1)
    const saved = mocks.saveDraft.mock.calls[0][1] as { nodes: { key: string; config: { model?: string } }[] }
    expect(saved.nodes.find((n) => n.key === 'draft')?.config.model).toBe('changed-model')
    expect(wrapper.find('.af-topbar').text()).toContain('已保存')
  })

  it('保存失败时冻结与冻结并发布都中止，并显示原因', async () => {
    mocks.saveDraft.mockRejectedValue(new ApiError({
      status: 422,
      title: 'Unprocessable Entity',
      detail: 'branch gate is missing an edge for low',
      code: 'DSL-BRANCH-001',
      traceId: 'trace-1',
      errors: [],
    } as never))
    const wrapper = await mountCanvas()
    const freezeBtn = wrapper.findAll('button').find((b) => b.text() === '冻结版本')
    await freezeBtn!.trigger('click')
    await flushPromises()
    expect(mocks.freeze).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('branch gate is missing an edge for low')

    const publishBtn = wrapper.findAll('button').find((b) => b.text() === '冻结并发布')
    await publishBtn!.trigger('click')
    await flushPromises()
    expect(mocks.freeze).not.toHaveBeenCalled()
  })

  it('保存失败时运行中止，不触发执行', async () => {
    mocks.saveDraft.mockRejectedValue(new ApiError({
      status: 422,
      title: 'Unprocessable Entity',
      detail: 'save failed reason',
      code: 'DSL-VALIDATION-001',
      traceId: 'trace-2',
      errors: [],
    } as never))
    const wrapper = await mountCanvas()
    const open = wrapper.findAll('button').find((b) => b.text() === '运行')
    await open!.trigger('click')
    await flushPromises()
    await wrapper.find('.af-modal .af-input').setValue('退款怎么申请')
    const confirm = wrapper.findAll('button').find((b) => b.text() === '触发执行')
    await confirm!.trigger('click')
    await flushPromises()
    expect(mocks.trigger).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('save failed reason')
  })

  it('应用模板必须等保存成功：失败时保留弹窗并提示原因，不宣称已保存', async () => {
    mocks.saveDraft.mockRejectedValue(new ApiError({
      status: 422,
      title: 'Unprocessable Entity',
      detail: 'template draft rejected',
      code: 'DSL-VALIDATION-001',
      traceId: 'trace-3',
      errors: [],
    } as never))
    const wrapper = await mountCanvas()
    const open = wrapper.findAll('button').find((b) => b.text() === '模板')
    await open!.trigger('click')
    await flushPromises()
    const first = wrapper.find('.af-modal button')
    expect(first.exists()).toBe(true)
    await first.trigger('click')
    await flushPromises()
    const confirm = wrapper.findAll('button').find((b) => b.text() === '确认替换')
    expect(confirm).toBeTruthy()
    await confirm!.trigger('click')
    await flushPromises()

    expect(mocks.saveDraft).toHaveBeenCalled()
    expect(wrapper.text()).toContain('template draft rejected')
    expect(wrapper.text()).not.toContain('草稿已保存')
    expect(wrapper.text()).toContain('确认替换')
  })

  it('只读成员看到无权限说明，编辑/冻结/发布/运行按钮均禁用且画布连接不生效', async () => {
    mocks.role = 'VIEWER'
    const wrapper = await mountCanvas()
    expect(wrapper.text()).toContain('只读成员')
    expect(wrapper.find('.af-palette').exists()).toBe(false)
    for (const label of ['模板', '默认模型', '搜索节点', '整理布局', '复制', '粘贴', 'DSL', '冻结版本', '冻结并发布', '运行']) {
      const btn = wrapper.findAll('button').find((b) => b.text() === label)
      expect(btn, label).toBeTruthy()
      expect(btn!.attributes('disabled'), label).toBeDefined()
    }
    flow(wrapper).vm.$emit('connect', { source: 'start', target: 'end' })
    await flushPromises()
    const edges = flow(wrapper).props('edges') as { id: string }[]
    expect(edges.map((e) => e.id)).toEqual(['start->draft', 'draft->end'])
  })

  it('编辑成员可以冻结与运行，但发布按钮禁用并提示需要管理员', async () => {
    mocks.role = 'EDITOR'
    const wrapper = await mountCanvas()
    expect(wrapper.text()).toContain('发布需管理员')
    const freezeBtn = wrapper.findAll('button').find((b) => b.text() === '冻结版本')
    const publishBtn = wrapper.findAll('button').find((b) => b.text() === '冻结并发布')
    const runBtn = wrapper.findAll('button').find((b) => b.text() === '运行')
    expect(freezeBtn!.attributes('disabled')).toBeUndefined()
    expect(runBtn!.attributes('disabled')).toBeUndefined()
    expect(publishBtn!.attributes('disabled')).toBeDefined()
    await publishBtn!.trigger('click')
    await flushPromises()
    expect(mocks.freeze).not.toHaveBeenCalled()
  })

  it('管理员可以冻结并发布', async () => {
    mocks.role = 'ADMIN'
    const wrapper = await mountCanvas()
    const publishBtn = wrapper.findAll('button').find((b) => b.text() === '冻结并发布')
    expect(publishBtn!.attributes('disabled')).toBeUndefined()
  })

  it('有未保存修改时离开会确认，卸载前会尽量保存一次', async () => {
    const wrapper = await mountCanvas()
    const llmBtn = wrapper
      .find('.af-palette')
      .findAll('button')
      .find((b) => b.find('.af-palette__type').text() === 'llm')
    await llmBtn!.trigger('click')
    await flushPromises()

    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false)
    expect(mocks.leaveGuard).toBeTypeOf('function')
    expect(await mocks.leaveGuard!()).toBe(false)
    expect(confirm).toHaveBeenCalled()
    confirm.mockRestore()

    wrapper.unmount()
    await flushPromises()
    expect(mocks.saveDraft).toHaveBeenCalledTimes(1)
  })

  it('本地有校验值时保存草稿带上 If-Match，成功后使用新校验值', async () => {
    const wrapper = await mountCanvas({ draftChecksum: 'sum-0' })
    mocks.saveDraft.mockResolvedValueOnce({ ok: true, checksum: 'sum-1' })

    await triggerEditorSave(wrapper)
    expect(mocks.saveDraft).toHaveBeenNthCalledWith(
      1, 'wf-1', expect.objectContaining({ dslVersion: '1.0' }), 'sum-0',
    )

    await triggerEditorSave(wrapper)
    expect(mocks.saveDraft).toHaveBeenNthCalledWith(
      2, 'wf-1', expect.objectContaining({ dslVersion: '1.0' }), 'sum-1',
    )
    wrapper.unmount()
  })

  it('没有本地校验值时保存不传 If-Match，兼容旧后端', async () => {
    const wrapper = await mountCanvas({ draftChecksum: null })
    await triggerEditorSave(wrapper)

    expect(mocks.saveDraft).toHaveBeenCalledTimes(1)
    expect(mocks.saveDraft.mock.calls[0]).toHaveLength(2)
    expect(mocks.saveDraft.mock.calls[0][0]).toBe('wf-1')
    wrapper.unmount()
  })

  it('409 冲突时不覆盖服务端草稿，重新加载后恢复保存流程', async () => {
    const mountResult = await mountCanvas({ draftChecksum: 'sum-0' })
    mocks.saveDraft.mockRejectedValueOnce(new ApiError({
      status: 409,
      title: '草稿冲突',
      detail: 'draft was modified by another editor',
      code: 'WF-DRAFT-CONFLICT-001',
      currentChecksum: 'server-sum',
      traceId: 'trace-conflict',
    } as never))
    mocks.saveDraft.mockResolvedValue({ ok: true, checksum: 'server-sum-next' })

    await triggerEditorSave(mountResult)

    expect(mocks.saveDraft).toHaveBeenCalledTimes(1)
    expect(mountResult.text()).toContain('草稿已被他人在别处修改')
    expect(mountResult.text()).toContain('重新加载服务端版本')
    expect(mountResult.text()).toContain('另存为新工作流')

    // 刷新服务端版本后，下一次保存带上新的校验值
    const serverDsl = {
      ...DSL,
      variables: { question: { type: 'string', required: true }, fromServer: { type: 'string' } },
    }
    mocks.detail.mockResolvedValue({
      definition: {
        seq: 1,
        id: 'wf-1',
        name: 'demo',
        description: null,
        status: 'DRAFT',
        currentVersionId: null,
        draftDsl: JSON.stringify(serverDsl),
        draftChecksum: 'server-sum',
        createdBy: 'u-other',
        createdAt: '2026-01-01T00:00:00Z',
        updatedAt: '2026-01-02T00:00:00Z',
      },
      versions: [],
    })
    const reload = mountResult.findAll('button').find((b) => b.text() === '重新加载服务端版本')
    await reload!.trigger('click')
    await flushPromises()

    expect(mountResult.text()).not.toContain('草稿已被他人在别处修改')
    expect(mocks.detail).toHaveBeenCalledTimes(2)

    await triggerEditorSave(mountResult)
    expect(mocks.saveDraft).toHaveBeenNthCalledWith(
      2, 'wf-1', expect.objectContaining({ dslVersion: '1.0' }), 'server-sum',
    )
    mountResult.unmount()
  })

  it('冲突时可以另存为新工作流而不覆盖原草稿', async () => {
    const mountResult = await mountCanvas({ draftChecksum: 'sum-0' })
    mocks.saveDraft.mockRejectedValueOnce(new ApiError({
      status: 409,
      title: '草稿冲突',
      detail: 'draft was modified by another editor',
      code: 'WF-DRAFT-CONFLICT-001',
      currentChecksum: 'server-sum',
    } as never))

    await triggerEditorSave(mountResult)

    const saveAs = mountResult.findAll('button').find((b) => b.text() === '另存为新工作流')
    await saveAs!.trigger('click')
    await flushPromises()

    expect(mocks.create).toHaveBeenCalledWith('demo（副本）')
    expect(mocks.saveDraft).toHaveBeenLastCalledWith('wf-copy', expect.objectContaining({ dslVersion: '1.0' }))
    expect(mocks.push).toHaveBeenCalledWith({ name: 'editor', params: { id: 'wf-copy' } })
    mountResult.unmount()
  })
})

describe('画布交互增强（第二轮）', () => {
  const EMPTY_DSL = { dslVersion: '1.0', variables: {}, nodes: [], edges: [] }

  beforeEach(() => {
    mocks.leaveGuard = null
    mocks.role = null
    mocks.query = {}
    mocks.workflowList.mockReset()
    mocks.workflowList.mockResolvedValue({ items: [], nextCursor: null })
    mocks.detail.mockReset()
    mocks.saveDraft.mockReset()
    mocks.saveDraft.mockResolvedValue({ ok: true, checksum: 'sum-draft' })
    mocks.create.mockReset()
    mocks.create.mockResolvedValue({ id: 'wf-copy' })
    mocks.freeze.mockReset()
    mocks.freeze.mockResolvedValue({ id: 'v-9', versionNo: 1, dslChecksum: 'sum-draft' })
    mocks.trigger.mockReset()
    mocks.trigger.mockResolvedValue({ executionId: 'ex-1' })
    mocks.connections.mockReset()
    mocks.connections.mockResolvedValue([
      {
        id: 'c-deepseek',
        tenantId: 'space-alpha',
        name: 'deepseek',
        type: 'LLM',
        authType: 'API_KEY',
        config: { models: ['deepseek-chat'], defaultModel: 'deepseek-chat' },
        enabled: true,
        hasCredential: true,
        inherited: false,
      },
    ])
    mocks.models.mockReset()
    mocks.models.mockResolvedValue({
      configured: true,
      defaultModel: 'deepseek-chat',
      models: ['deepseek-chat', 'deepseek-reasoner'],
      error: null,
    })
  })

  function nodesOf(wrapper: Awaited<ReturnType<typeof mountCanvas>>) {
    return flow(wrapper).props('nodes') as {
      id: string
      position: { x: number; y: number }
      selected?: boolean
      data: { nodeType: string; label: string; config: Record<string, unknown> }
    }[]
  }

  function edgesOf(wrapper: Awaited<ReturnType<typeof mountCanvas>>) {
    return flow(wrapper).props('edges') as { id: string; source: string; target: string; label?: string }[]
  }

  it('把节点从面板拖到画布时，新节点落在松开鼠标的位置', async () => {
    const wrapper = await mountCanvas()
    await wrapper.find('.af-pane').trigger('drop', {
      clientX: 123,
      clientY: 77,
      dataTransfer: {
        getData: (type: string) => (type === 'application/x-agentflow-node' ? 'llm' : ''),
      },
    })
    await flushPromises()
    const created = nodesOf(wrapper).find((n) => n.id.startsWith('llm_'))
    expect(created).toBeTruthy()
    expect(created!.position).toEqual({ x: 123, y: 77 })
  })

  it('Ctrl+Z / Ctrl+Shift+Z 撤销与重做新增节点和配置修改', async () => {
    const wrapper = await mountCanvas()
    const llmBtn = wrapper
      .find('.af-palette')
      .findAll('button')
      .find((b) => b.find('.af-palette__type').text() === 'llm')
    await llmBtn!.trigger('click')
    await flushPromises()
    expect(nodesOf(wrapper)).toHaveLength(4)

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'z', ctrlKey: true }))
    await flushPromises()
    expect(nodesOf(wrapper)).toHaveLength(3)

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'z', ctrlKey: true, shiftKey: true }))
    await flushPromises()
    expect(nodesOf(wrapper)).toHaveLength(4)

    // 配置修改同样可撤销
    flow(wrapper).vm.$emit('nodeClick', { node: { id: 'draft' } })
    await flushPromises()
    const drawer = wrapper.findComponent({ name: 'ConfigDrawer' })
    drawer.vm.$emit('update', {
      key: 'draft',
      type: 'llm',
      config: { provider: 'openai-compatible', model: 'changed-model', promptTemplate: '{{ vars.question }}' },
    })
    await flushPromises()
    expect(nodesOf(wrapper).find((n) => n.id === 'draft')?.data.config.model).toBe('changed-model')

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'z', ctrlKey: true }))
    await flushPromises()
    expect(nodesOf(wrapper).find((n) => n.id === 'draft')?.data.config.model).toBe('deepseek-chat')
  })

  it('拖动节点位置后 Ctrl+Z 恢复到拖动前的位置', async () => {
    const wrapper = await mountCanvas()
    const before = nodesOf(wrapper).find((n) => n.id === 'draft')!.position
    const moved = nodesOf(wrapper).map((n) =>
      n.id === 'draft' ? { ...n, position: { x: 640, y: 420 } } : n,
    )
    flow(wrapper).vm.$emit('nodeDragStart', { nodes: [moved[1]] })
    flow(wrapper).vm.$emit('update:nodes', moved)
    await flushPromises()
    flow(wrapper).vm.$emit('nodeDragStop', { nodes: [moved[1]] })
    await flushPromises()
    expect(nodesOf(wrapper).find((n) => n.id === 'draft')!.position).toEqual({ x: 640, y: 420 })

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'z', ctrlKey: true }))
    await flushPromises()
    expect(nodesOf(wrapper).find((n) => n.id === 'draft')!.position).toEqual(before)
  })

  it('拖动连线端点改接节点；违反连线规则时保持原连线并提示', async () => {
    const wrapper = await mountCanvas()
    // 非法：把终点改到 start
    flow(wrapper).vm.$emit('edgeUpdate', {
      edge: { id: 'draft->end' },
      connection: { source: 'draft', target: 'start' },
    })
    await flushPromises()
    expect(edgesOf(wrapper).map((e) => e.id)).toEqual(['start->draft', 'draft->end'])
    expect(wrapper.text()).toContain('start 是入口')

    // 合法：draft->end 改接为 start->end
    flow(wrapper).vm.$emit('edgeUpdate', {
      edge: { id: 'draft->end' },
      connection: { source: 'start', target: 'end' },
    })
    await flushPromises()
    expect(edgesOf(wrapper).map((e) => e.id)).toEqual(['start->draft', 'start->end'])
  })

  it('Ctrl 多选后可批量复制粘贴（含节点间连线）并批量删除', async () => {
    const wrapper = await mountCanvas()
    flow(wrapper).vm.$emit('nodeClick', { node: { id: 'draft' } })
    await flushPromises()
    flow(wrapper).vm.$emit('nodeClick', { node: { id: 'end' }, event: { ctrlKey: true } })
    await flushPromises()
    expect(wrapper.text()).toContain('已选 2 个节点')

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'c', ctrlKey: true }))
    await flushPromises()
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'v', ctrlKey: true }))
    await flushPromises()
    expect(nodesOf(wrapper)).toHaveLength(5)
    // 原 2 条 + 复制出来的 draft->end
    expect(edgesOf(wrapper)).toHaveLength(3)
    const pasted = edgesOf(wrapper).filter((e) => !['start->draft', 'draft->end'].includes(e.id))
    expect(pasted).toHaveLength(1)
    expect(nodesOf(wrapper).filter((n) => n.selected).length).toBe(2)

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Delete' }))
    await flushPromises()
    expect(nodesOf(wrapper)).toHaveLength(3)
    expect(edgesOf(wrapper)).toHaveLength(2)
  })

  it('校验问题可点开列表并点击定位选中对应连线', async () => {
    const broken = {
      ...CONDITION_DSL,
      edges: [
        { from: 'start', to: 'gate' },
        { from: 'gate', to: 'end' },
      ],
    }
    const wrapper = await mountCanvas(broken)
    const issueBtn = wrapper.findAll('button').find((b) => b.text().includes('处校验问题'))
    expect(issueBtn).toBeTruthy()
    await issueBtn!.trigger('click')
    await flushPromises()
    const panel = wrapper.find('.af-issue-panel')
    expect(panel.exists()).toBe(true)
    const item = panel.findAll('.af-issue-panel__item').find((b) => b.text().includes('缺少分支标签'))
    expect(item).toBeTruthy()
    await item!.trigger('click')
    await flushPromises()
    expect(wrapper.find('.af-selection').text()).toContain('连线 gate → end')
  })

  it('运行前存在阻塞校验问题时在弹窗提示并禁用触发执行', async () => {
    const wrapper = await mountCanvas(CONDITION_DSL)
    await wrapper.findAll('button').find((b) => b.text() === '运行')!.trigger('click')
    await flushPromises()
    expect(wrapper.find('.af-modal').text()).toContain('处校验问题，修复后才能运行')
    const confirm = wrapper.findAll('button').find((b) => b.text() === '触发执行')
    expect(confirm!.attributes('disabled')).toBeDefined()
    await confirm!.trigger('click')
    await flushPromises()
    expect(mocks.trigger).not.toHaveBeenCalled()
  })

  it('接口返回的字段级校验错误完整展示（不丢失字段与说明）', async () => {
    mocks.saveDraft.mockRejectedValue(
      new ApiError({
        status: 422,
        title: 'Unprocessable Entity',
        detail: 'DSL validation failed',
        code: 'DSL-VALIDATION-001',
        traceId: 'trace-422',
        errors: [
          { field: 'gate', message: 'DSL-BRANCH-001: branch gate is missing an edge for low' },
          { field: '-', message: 'DSL-REF-001: 引用未声明变量 vars.ghost' },
        ],
      } as never),
    )
    const wrapper = await mountCanvas({ draftChecksum: 'sum-0' })
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 's', ctrlKey: true }))
    await flushPromises()
    const box = wrapper.find('.af-error-box')
    expect(box.text()).toContain('gate')
    expect(box.text()).toContain('DSL-BRANCH-001: branch gate is missing an edge for low')
    expect(box.text()).toContain('DSL-REF-001: 引用未声明变量 vars.ghost')
  })

  it('新用户第一次进入空白画布时显示三步引导，并可打开可直接运行的示例模板', async () => {
    window.localStorage.clear()
    const wrapper = await mountCanvas(EMPTY_DSL)
    expect(wrapper.text()).toContain('1 · 添加节点')
    await wrapper.findAll('button').find((b) => b.text() === '下一步')!.trigger('click')
    expect(wrapper.text()).toContain('2 · 连接与配置')
    await wrapper.findAll('button').find((b) => b.text() === '下一步')!.trigger('click')
    expect(wrapper.text()).toContain('3 · 运行与调试')
    await wrapper.findAll('button').find((b) => b.text() === '打开示例模板')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('从模板新建')
    expect(wrapper.text()).toContain('单模型问答')
    expect(window.localStorage.getItem('af.canvas.onboarded.v1')).toBe('1')
    window.localStorage.clear()
  })

  it('从执行详情跳转而来的 node + preview 参数会定位节点并打开试跑面板', async () => {
    mocks.query = { node: 'draft', preview: '1' }
    const wrapper = await mountCanvas()
    await flushPromises()
    expect(wrapper.text()).toContain('试跑到这里')
    expect(wrapper.find('.af-selection').text()).toContain('节点 draft')
  })

  it('节点较多时开启视口裁剪并显示缩略图，小图不显示', async () => {
    const small = await mountCanvas()
    expect(flow(small).props('onlyRenderVisibleElements')).toBe(false)
    expect(small.find('.af-minimap').exists()).toBe(false)

    const many: {
      key: string
      type: string
      config: Record<string, unknown>
    }[] = [{ key: 'start', type: 'start', config: {} }]
    for (let i = 0; i < 30; i += 1) {
      many.push({
        key: `n${i}`,
        type: 'transform',
        config: { mappings: [{ target: `vars.v${i}`, template: 'x' }] },
      })
    }
    many.push({ key: 'end', type: 'end', config: { resultMapping: { out: '{{ vars.v0 }}' } } })
    const edges = many.slice(1).map((n, i) => ({ from: many[i].key, to: n.key }))
    const big = await mountCanvas({
      dslVersion: '1.0',
      variables: {},
      nodes: many.map((n, i) => ({ ...n, position: { x: i * 210, y: (i % 4) * 120 } })),
      edges,
    })
    await flushPromises()
    expect(flow(big).props('onlyRenderVisibleElements')).toBe(true)
    expect(big.find('.af-minimap').exists()).toBe(true)
    expect(big.findAll('.af-minimap__node').length).toBeGreaterThanOrEqual(32)
  })

  it('框选结束后同步选中集合，可批量移动与删除（保留至少一个 end）', async () => {
    const wrapper = await mountCanvas()
    const store = {
      getSelectedNodes: { value: [{ id: 'start' }, { id: 'draft' }] },
      fitView: vi.fn(),
      setCenter: vi.fn(),
    }
    flow(wrapper).vm.$emit('init', store)
    await flushPromises()
    flow(wrapper).vm.$emit('selectionEnd')
    await flushPromises()
    expect(wrapper.text()).toContain('已选 2 个节点')

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Delete' }))
    await flushPromises()
    expect(nodesOf(wrapper).map((n) => n.id)).toEqual(['end'])
    expect(edgesOf(wrapper)).toHaveLength(0)
  })

  it('缩略图点击会通过 Vue Flow 实例移动视口', async () => {
    const chain: { key: string; type: string; config: Record<string, unknown> }[] = Array.from(
      { length: 5 },
      (_, i) => ({
        key: i === 0 ? 'start' : `t${i}`,
        type: i === 0 ? 'start' : 'transform',
        config: i === 0 ? {} : { mappings: [{ target: `vars.v${i}`, template: 'x' }] },
      }),
    )
    chain.push({ key: 'end', type: 'end', config: { resultMapping: { out: 'x' } } })
    const dsl = {
      dslVersion: '1.0',
      variables: {},
      nodes: chain.map((n, i) => ({ ...n, position: { x: i * 220, y: 120 } })),
      edges: chain.slice(1).map((n, i) => ({ from: chain[i].key, to: n.key })),
    }
    const wrapper = await mountCanvas(dsl)
    const setCenter = vi.fn()
    flow(wrapper).vm.$emit('init', { setCenter, fitView: vi.fn() })
    await flushPromises()
    const minimap = wrapper.find('.af-minimap')
    expect(minimap.exists()).toBe(true)
    await minimap.find('svg').trigger('pointerdown', { clientX: 80, clientY: 50, pointerId: 1 })
    expect(setCenter).toHaveBeenCalled()
  })

  it('窄屏下画布退化为只读预览并说明原因', async () => {
    const original = window.innerWidth
    Object.defineProperty(window, 'innerWidth', { configurable: true, writable: true, value: 800 })
    try {
      const wrapper = await mountCanvas()
      window.dispatchEvent(new Event('resize'))
      await flushPromises()
      expect(wrapper.text()).toContain('窄屏只读预览')
      expect(wrapper.find('.af-palette').exists()).toBe(false)
      const run = wrapper.findAll('button').find((b) => b.text() === '运行')
      expect(run!.attributes('disabled')).toBeDefined()
      expect(run!.attributes('title')).toContain('窄屏')
      expect(flow(wrapper).props('nodesDraggable')).toBe(false)
    } finally {
      Object.defineProperty(window, 'innerWidth', { configurable: true, writable: true, value: original })
      window.dispatchEvent(new Event('resize'))
    }
  })
})
