import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type * as ApiModule from '@/api'
import ConfigDrawer from '@/components/canvas/ConfigDrawer.vue'
import type { DslNode } from '@/dsl/types'
import type { ConnectorDto } from '@/types/api'

const mocks = vi.hoisted(() => ({
  probeTools: vi.fn(),
  probeResources: vi.fn(),
  probePrompts: vi.fn(),
  workflowDetail: vi.fn(),
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    connectorApi: {
      ...actual.connectorApi,
      probeMcpTools: mocks.probeTools,
      probeMcpResources: mocks.probeResources,
      probeMcpPrompts: mocks.probePrompts,
    },
    workflowApi: { ...actual.workflowApi, detail: mocks.workflowDetail },
  }
})

function connector(partial: Partial<ConnectorDto> & Pick<ConnectorDto, 'id' | 'name' | 'type'>): ConnectorDto {
  return {
    tenantId: 's1',
    authType: 'API_KEY',
    config: {},
    enabled: true,
    hasCredential: true,
    inherited: false,
    ...partial,
  }
}

const CONNECTORS: ConnectorDto[] = [
  connector({
    id: 'c-llm',
    name: 'deepseek',
    type: 'LLM',
    config: { models: ['deepseek-chat'], defaultModel: 'deepseek-chat' },
  }),
  connector({
    id: 'c-http',
    name: 'crm',
    type: 'HTTP',
    config: { operations: { search: { method: 'POST', path: '/search' } } },
  }),
  connector({ id: 'c-mcp', name: 'mcp-docs', type: 'MCP' }),
]

function mountDrawer(node: DslNode, extra: Record<string, unknown> = {}) {
  return mount(ConfigDrawer, {
    props: {
      node,
      issues: [],
      modelCatalog: { loaded: true, configured: true, error: null, models: ['deepseek-chat'] },
      llmConnections: [
        { id: 'c-llm', name: 'deepseek', models: ['deepseek-chat'], defaultModel: 'deepseek-chat' },
      ],
      connectors: CONNECTORS,
      variables: { question: { type: 'string', required: true }, count: { type: 'integer' } },
      upstreamNodes: [{ key: 'retrieve', type: 'retrieval', label: '检索' }],
      ...extra,
    },
  })
}

function lastConfig(wrapper: ReturnType<typeof mountDrawer>): Record<string, unknown> {
  const events = wrapper.emitted('update') ?? []
  const node = events.at(-1)?.[0] as DslNode
  return node.config
}

/** 模拟画布父组件：把最近一次 update 写回 props，便于继续下一步交互。 */
async function applyLastUpdate(wrapper: ReturnType<typeof mountDrawer>): Promise<void> {
  const events = wrapper.emitted('update') ?? []
  const node = events.at(-1)?.[0] as DslNode
  await wrapper.setProps({ node })
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.probeTools.mockResolvedValue({ ok: true, tools: [{ name: 'web_search', description: '搜索', inputSchema: {} }], errorCode: null })
  mocks.probeResources.mockResolvedValue({
    ok: true,
    resources: [{ uri: 'docs://faq', name: 'FAQ', description: '常见问题', mimeType: 'text/markdown' }],
    errorCode: null,
  })
  mocks.probePrompts.mockResolvedValue({
    ok: true,
    prompts: [{ name: 'summarize', description: '总结文档', arguments: [{ name: 'topic', description: '主题', required: true }] }],
    errorCode: null,
  })
  mocks.workflowDetail.mockResolvedValue({
    definition: {},
    versions: [{ id: 'wfv-1', versionNo: 1 }, { id: 'wfv-2', versionNo: 2 }],
  })
})

describe('配置抽屉：引用选择器与提示', () => {
  it('从变量 / 上游输出选择器插入引用到提示词模板', async () => {
    const wrapper = mountDrawer({
      key: 'draft',
      type: 'llm',
      config: { provider: 'openai-compatible', model: 'deepseek-chat', promptTemplate: '问题：' },
    })
    const pickers = wrapper.findAll('details.af-refpick')
    expect(pickers.length).toBeGreaterThanOrEqual(2)
    const promptPicker = pickers[1]
    const varBtn = promptPicker.findAll('button').find((b) => b.text().includes('{{ vars.question }}'))
    expect(varBtn).toBeTruthy()
    await varBtn!.trigger('click')
    expect(lastConfig(wrapper).promptTemplate).toBe('问题： {{ vars.question }}')

    const upstreamBtn = promptPicker.findAll('button').find((b) => b.text().includes('nodes.retrieve.output.text'))
    expect(upstreamBtn).toBeTruthy()
    await upstreamBtn!.trigger('click')
    expect(lastConfig(wrapper).promptTemplate).toContain('nodes.retrieve.output.text')
  })

  it('表达式字段插入裸引用（condition.when）', async () => {
    const wrapper = mountDrawer({
      key: 'gate',
      type: 'condition',
      config: { cases: [{ name: 'yes', when: 'True' }], elseBranch: 'default' },
    })
    const picker = wrapper.find('details.af-refpick')
    const varBtn = picker.findAll('button').find((b) => b.text().includes('vars.count'))
    await varBtn!.trigger('click')
    expect(lastConfig(wrapper).cases).toEqual([{ name: 'yes', when: 'True vars.count' }])
  })

  it('系统提示词里疑似密钥时明确警告并说明不是保密位置', () => {
    const wrapper = mountDrawer({
      key: 'draft',
      type: 'llm',
      config: {
        systemPrompt: '使用 sk-live-AbCdEfGhIjKlMnOpQrStUvWx123456 调用',
        promptTemplate: 'ok',
      },
    })
    const warn = wrapper.find('.af-warn-box')
    expect(warn.exists()).toBe(true)
    expect(warn.text()).toContain('疑似包含密钥')
    expect(warn.text()).toContain('并不是保密位置')
    expect(warn.text()).toContain('systemPrompt')
    // 明文不在界面上回显
    expect(wrapper.text()).not.toContain('AbCdEfGhIjKlMnOpQrStUvWx')
  })

  it('每个节点类型在抽屉里显示使用说明', () => {
    const wrapper = mountDrawer({ key: 'loop_1', type: 'loop', config: { body: { nodes: [], edges: [] } } })
    expect(wrapper.find('.af-drawer__help').text()).toContain('遍历数组')
  })
})

describe('配置抽屉：连接器与 MCP 结构化编辑', () => {
  it('tool 节点从连接器下拉选择，operation 候选来自 HTTP operations', async () => {
    const wrapper = mountDrawer({ key: 't1', type: 'tool', config: { connectorId: '', operation: '' } })
    const select = wrapper.findAll('select').find((s) => s.text().includes('crm'))
    expect(select).toBeTruthy()
    expect(select!.text()).toContain('mcp-docs')
    expect(select!.text()).not.toContain('deepseek')
    await select!.setValue('c-http')
    expect(lastConfig(wrapper).connectorId).toBe('c-http')
    expect(lastConfig(wrapper).operation).toBe('')
    await applyLastUpdate(wrapper)
    const options = wrapper.findAll('#af-tool-operations option').map((o) => o.attributes('value'))
    expect(options).toEqual(['search'])
  })

  it('MCP 节点可拉取资源 / 提示清单，并按提示参数结构化填写 argumentsMapping', async () => {
    const wrapper = mountDrawer({
      key: 'm1',
      type: 'mcp',
      config: { connectorId: 'c-mcp', capability: 'resource', uri: '' },
    })
    const loadBtn = wrapper.findAll('button').find((b) => b.text().includes('拉取 MCP 清单'))
    expect(loadBtn).toBeTruthy()
    await loadBtn!.trigger('click')
    await flushPromises()
    expect(mocks.probeResources).toHaveBeenCalledWith('c-mcp')
    expect(mocks.probePrompts).toHaveBeenCalledWith('c-mcp')
    expect(wrapper.text()).toContain('1 个资源、1 个提示')
    const resourceValues = wrapper.findAll('#af-mcp-resources option').map((o) => o.attributes('value'))
    expect(resourceValues).toEqual(['docs://faq'])

    // 切到提示模板
    const capability = wrapper.findAll('select').find((s) => s.html().includes('prompts/get'))
    await capability!.setValue('prompt')
    await applyLastUpdate(wrapper)
    const promptValues = wrapper.findAll('#af-mcp-prompts option').map((o) => o.attributes('value'))
    expect(promptValues).toEqual(['summarize'])
    const promptInput = wrapper.find('input[list="af-mcp-prompts"]')
    await promptInput.setValue('summarize')
    expect(lastConfig(wrapper).promptName).toBe('summarize')
    await applyLastUpdate(wrapper)
    // 清单里声明的参数 topic 以结构化字段展示
    expect(wrapper.text()).toContain('topic')
    const argInput = wrapper.find('.af-mapping-row input')
    await argInput.setValue('{{ vars.question }}')
    expect(lastConfig(wrapper).argumentsMapping).toEqual({ topic: '{{ vars.question }}' })
  })
})

describe('配置抽屉：Agent / 并行 / 循环 / 子流程', () => {
  it('agent 节点可选择模型来源与其他模型连接一致', async () => {
    const wrapper = mountDrawer({
      key: 'a1',
      type: 'agent',
      config: { provider: 'openai-compatible', model: 'deepseek-chat', userPromptTemplate: '{{ vars.question }}' },
    })
    const source = wrapper.findAll('select')[0]
    expect(source.text()).toContain('进程默认')
    expect(source.text()).toContain('deepseek（1 个模型）')
    await source.setValue('c-llm')
    expect(lastConfig(wrapper).connectionId).toBe('c-llm')

    const ops = wrapper
      .findAll('button')
      .find((b) => b.text().includes('从常见模型快速接入'))
    await ops!.trigger('click')
    expect(wrapper.emitted('pick-model')).toHaveLength(1)
  })

  it('agent 工具列表用结构化表单增删改，schema 非法时就地提示', async () => {
    const wrapper = mountDrawer({
      key: 'a1',
      type: 'agent',
      config: {
        model: 'deepseek-chat',
        tools: [{ name: 'lookup', description: '查询', connectorId: 'c-http', operation: 'search', parametersSchema: { type: 'object', properties: {} } }],
      },
    })
    expect(wrapper.find('.af-tool-card').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('tools（JSON 数组）')
    // 修改 description
    const desc = wrapper.find('.af-tool-card input[placeholder="给模型看的用途说明"]')
    await desc.setValue('按关键词查询')
    expect((lastConfig(wrapper).tools as Record<string, unknown>[])[0].description).toBe('按关键词查询')

    // 非法 schema 不写回且显示错误
    const schema = wrapper.find('.af-tool-card textarea')
    await schema.setValue('{bad json')
    expect(wrapper.find('.af-tool-card .af-danger').text()).toContain('JSON 解析失败')
    expect(((lastConfig(wrapper).tools as Record<string, unknown>[])[0].parametersSchema as Record<string, unknown>).type).toBe('object')

    // 合法 schema 写回
    await schema.setValue('{"type":"object","properties":{"q":{"type":"string"}}}')
    expect((lastConfig(wrapper).tools as Record<string, unknown>[])[0].parametersSchema).toEqual({
      type: 'object',
      properties: { q: { type: 'string' } },
    })

    const add = wrapper.findAll('button').find((b) => b.text() === '+ 添加工具')
    await add!.trigger('click')
    const tools = lastConfig(wrapper).tools as Record<string, unknown>[]
    expect(tools).toHaveLength(2)
    expect(tools[1].operation).toBe('')
    await applyLastUpdate(wrapper)
    const removeBtns = wrapper.findAll('.af-tool-card').map((card) => card.findAll('button').find((b) => b.text() === '删除'))
    await removeBtns[0]!.trigger('click')
    expect((lastConfig(wrapper).tools as Record<string, unknown>[]).map((t) => t.name)).toEqual(['tool_2'])
  })

  it('parallel 节点提供分支增删改（无需直接编辑 JSON）', async () => {
    const branches = {
      a: { nodes: [{ key: 'a_step', type: 'transform', config: {} }], edges: [] },
      b: { nodes: [{ key: 'b_step', type: 'transform', config: {} }], edges: [] },
    }
    const wrapper = mountDrawer({ key: 'fan', type: 'parallel', config: { branches, join: 'all' } })
    const rows = wrapper.findAll('.af-subgraph-row')
    expect(rows).toHaveLength(2)
    expect(rows[0].text()).toContain('a')
    expect(rows[1].text()).toContain('b')

    const add = wrapper.findAll('button').find((b) => b.text() === '+ 添加分支')
    await add!.trigger('click')
    const next = lastConfig(wrapper).branches as Record<string, { nodes: unknown[]; edges: unknown[] }>
    expect(Object.keys(next)).toHaveLength(3)
    const added = Object.keys(next).find((k) => !['a', 'b'].includes(k))!
    expect(next[added].nodes).toHaveLength(2)
    expect(next[added].edges).toHaveLength(1)

    // 重命名
    const rename = wrapper.findAll('.af-branch-card input')[0]
    await rename.setValue('kb2')
    await rename.trigger('change')
    expect(Object.keys(lastConfig(wrapper).branches as Record<string, unknown>)).toEqual(['kb2', 'b'])

    // 删除（用新挂载验证无累计状态）
    const fresh = mountDrawer({ key: 'fan', type: 'parallel', config: { branches, join: 'all' } })
    const del = fresh.findAll('.af-subgraph-row')[1].findAll('button').find((b) => b.text() === '删除')
    await del!.trigger('click')
    expect(Object.keys(lastConfig(fresh).branches as Record<string, unknown>)).toEqual(['a'])
  })

  it('loop 节点结构化展示循环体与 collect，并保留高级 JSON', async () => {
    const wrapper = mountDrawer({
      key: 'loop_1',
      type: 'loop',
      config: {
        itemsExpression: 'vars.items',
        itemVar: 'item',
        indexVar: 'index',
        body: {
          nodes: [
            { key: 'body_step', type: 'transform', config: {} },
            { key: 'body_end', type: 'end', config: {} },
          ],
          edges: [{ from: 'body_step', to: 'body_end' }],
        },
      },
    })
    expect(wrapper.text()).toContain('body_step')
    expect(wrapper.text()).toContain('body_end')
    const into = wrapper.find('input[placeholder="写入变量 into，如 results"]')
    const item = wrapper.find('input[placeholder="元素模板，如 {{ vars.item }}"]')
    await into.setValue('results')
    expect(lastConfig(wrapper).collect).toBeUndefined()
    await applyLastUpdate(wrapper)
    await item.setValue('{{ vars.item }}')
    expect(lastConfig(wrapper).collect).toEqual({ into: 'results', item: '{{ vars.item }}' })
    expect(wrapper.find('details.af-advanced-json').text()).toContain('高级：直接编辑 body JSON')
  })

  it('subworkflow 节点用列表接口的下拉选择工作流，并加载固定版本候选', async () => {
    const wrapper = mountDrawer(
      {
        key: 'sub',
        type: 'subworkflow',
        config: { definitionId: '', versionPolicy: 'FIXED', versionId: '' },
      },
      { workflowOptions: [{ id: 'wf-target', name: '目标流程' }] },
    )
    const select = wrapper.findAll('select').find((s) => s.text().includes('目标流程'))
    expect(select).toBeTruthy()
    await select!.setValue('wf-target')
    await flushPromises()
    expect(lastConfig(wrapper).definitionId).toBe('wf-target')
    expect(lastConfig(wrapper).versionId).toBeUndefined()
    expect(mocks.workflowDetail).toHaveBeenCalledWith('wf-target')
    const versionValues = wrapper.findAll('#af-subwf-versions option').map((o) => o.attributes('value'))
    expect(versionValues).toEqual(['wfv-1', 'wfv-2'])
  })

  it('不支持的节点禁用试跑按钮并说明原因', () => {
    const wrapper = mountDrawer({
      key: 'loop_1',
      type: 'loop',
      config: { body: { nodes: [], edges: [] } },
    })
    const btn = wrapper.findAll('button').find((b) => b.text() === '试跑此节点')
    expect(btn!.attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('试跑不可用')
    expect(btn!.attributes('title')).toContain('循环节点不支持试跑')
  })
})