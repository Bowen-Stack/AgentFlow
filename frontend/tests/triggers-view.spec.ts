import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type * as ApiModule from '@/api'
import { ApiError } from '@/api/http'
import TriggersView from '@/views/TriggersView.vue'

const mocks = vi.hoisted(() => ({
  detail: vi.fn(),
  list: vi.fn(),
  create: vi.fn(),
  patch: vi.fn(),
  rotate: vi.fn(),
  remove: vi.fn(),
  previewCron: vi.fn(),
  workflowPatch: vi.fn(),
  role: null as string | null,
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    workflowApi: { ...actual.workflowApi, detail: mocks.detail, patch: mocks.workflowPatch },
    triggerApi: {
      list: mocks.list,
      create: mocks.create,
      patch: mocks.patch,
      rotate: mocks.rotate,
      remove: mocks.remove,
      previewCron: mocks.previewCron,
    },
  }
})

vi.mock('vue-router', () => ({ useRoute: () => ({ params: { id: 'wf-1' } }) }))

vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({
    user: mocks.role
      ? { memberships: [{ tenantId: 's1', name: 'Space One', type: 'SPACE', role: mocks.role }] }
      : null,
    currentSpaceId: 's1',
  }),
}))

const DRAFT = JSON.stringify({
  dslVersion: '1.0',
  variables: { question: { type: 'string', required: true } },
  nodes: [
    { key: 'start', type: 'start', config: {} },
    { key: 'end', type: 'end', config: { resultMapping: { a: '{{ vars.question }}' } } },
  ],
  edges: [{ from: 'start', to: 'end' }],
})

function detail(published = true) {
  return {
    definition: {
      seq: 1, id: 'wf-1', tenantId: 't', name: '售后问答', description: null,
      status: 'PUBLISHED', currentVersionId: published ? 'v-1' : null,
      maxConcurrent: 0, draftDsl: DRAFT,
      draftChecksum: 'c', createdBy: 'u', createdAt: null, updatedAt: null,
    },
    versions: [],
  }
}

const WEBHOOK = {
  id: 'tr-1', type: 'WEBHOOK' as const, token: 'tok-abc', secret: 'sec-123', hasSecret: true,
  cron: null, timezone: 'Asia/Shanghai', enabled: true, variables: {},
  versionId: null, lastFiredAt: null, lastSlotAt: null, nextFireAt: null,
  nextFireTimes: [], createdAt: '2026-01-01T00:00:00Z',
}

const SCHEDULE = {
  id: 'tr-2', type: 'SCHEDULE' as const, token: 'tok-sch', secret: 'sec-sch', hasSecret: true,
  cron: '0 0 9 * * *', timezone: 'Asia/Shanghai', enabled: true,
  misfirePolicy: 'CATCH_UP_LATEST' as const, variables: {},
  versionId: null, lastFiredAt: '2026-11-20T01:37:00Z', lastSlotAt: '2026-11-20 09:00',
  lastOutcome: 'FIRE' as const,
  nextFireAt: '2026-11-21 09:00', nextFireTimes: ['2026-11-21 09:00', '2026-11-22 09:00'],
  createdAt: '2026-01-01T00:00:00Z',
}

async function mountView() {
  const wrapper = mount(TriggersView)
  await flushPromises()
  return wrapper
}

describe('触发页', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.role = null
    mocks.detail.mockResolvedValue(detail())
    mocks.list.mockResolvedValue([])
    mocks.create.mockResolvedValue(WEBHOOK)
    mocks.patch.mockResolvedValue(WEBHOOK)
    mocks.rotate.mockResolvedValue(WEBHOOK)
    mocks.remove.mockResolvedValue({ ok: true })
    mocks.workflowPatch.mockResolvedValue({ ok: true })
    mocks.previewCron.mockResolvedValue({
      cron: '0 0 9 * * *',
      timezone: 'Asia/Shanghai',
      times: ['2026-11-21 09:00', '2026-11-22 09:00', '2026-11-23 09:00'],
    })
  })

  it('没有 webhook 时给出创建入口', async () => {
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('创建 Webhook')
    expect(wrapper.text()).toContain('创建定时触发')
  })

  it('已创建时展示可直接复制的入口地址', async () => {
    mocks.list.mockResolvedValue([WEBHOOK])
    const wrapper = await mountView()
    const url = (wrapper.find('input[readonly]').element as HTMLInputElement).value
    expect(url).toContain('/api/v1/hooks/tok-abc')
    expect(wrapper.text()).toContain('轮换令牌')
  })

  it('创建 webhook 调用后端并刷新列表', async () => {
    const wrapper = await mountView()
    const create = wrapper.findAll('button').find((b) => b.text() === '创建 Webhook')
    await create!.trigger('click')
    await flushPromises()
    expect(mocks.create).toHaveBeenCalledWith('wf-1', {
      type: 'WEBHOOK',
      requireSignature: true,
    })
    expect(mocks.list).toHaveBeenCalledTimes(2)
  })

  it('新建 Webhook 默认开启必须签名，取消勾选后按 false 创建', async () => {
    const wrapper = await mountView()
    const signature = wrapper
      .findAll('label')
      .find((l) => l.text().includes('必须签名'))!
      .find('input')
    expect((signature.element as HTMLInputElement).checked).toBe(true)
    await signature.setValue(false)
    const create = wrapper.findAll('button').find((b) => b.text() === '创建 Webhook')
    await create!.trigger('click')
    await flushPromises()
    expect(mocks.create).toHaveBeenCalledWith('wf-1', {
      type: 'WEBHOOK',
      requireSignature: false,
    })
  })

  it('已有 Webhook 展示并切换必须签名开关，请求带 requireSignature', async () => {
    mocks.list.mockResolvedValue([{ ...WEBHOOK, requireSignature: true }])
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('已开启「必须签名」')
    expect(wrapper.text()).not.toContain('签名可选')
    const signature = wrapper
      .findAll('label')
      .find((l) => l.text().trim() === '必须签名')!
      .find('input')
    expect((signature.element as HTMLInputElement).checked).toBe(true)
    await signature.setValue(false)
    await flushPromises()
    expect(mocks.patch).toHaveBeenCalledWith('tr-1', { requireSignature: false })
  })

  it('旧版后端缺 requireSignature 字段时不报错，按默认开启展示', async () => {
    mocks.list.mockResolvedValue([{ ...WEBHOOK }])
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('已开启「必须签名」')
    const signature = wrapper
      .findAll('label')
      .find((l) => l.text().trim() === '必须签名')!
      .find('input')
    expect((signature.element as HTMLInputElement).checked).toBe(true)
  })

  it('只读成员看不到完整触发地址与管理操作，只看到无权限提示', async () => {
    mocks.role = 'VIEWER'
    mocks.list.mockResolvedValue([{ ...WEBHOOK, token: 'abcd****wxyz', requireSignature: true }])
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('只读成员没有管理权限')
    expect(wrapper.text()).toContain('不显示可复制的完整触发地址')
    expect(wrapper.text()).toContain('abcd****wxyz')
    expect(wrapper.text()).not.toContain('/api/v1/hooks/abcd****wxyz')
    expect(wrapper.text()).not.toContain('轮换令牌')
    expect(wrapper.text()).not.toContain('创建 Webhook')
    expect(mocks.previewCron).not.toHaveBeenCalled()
  })

  it('只读成员即使旧版后端返回完整令牌也不展示可复制的地址', async () => {
    mocks.role = 'VIEWER'
    mocks.list.mockResolvedValue([{ ...WEBHOOK, token: 'tok-full-secret', requireSignature: true }])
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('只读成员没有管理权限')
    expect(wrapper.text()).not.toContain('tok-full-secret')
    expect(wrapper.text()).not.toContain('/api/v1/hooks/')
    expect(wrapper.text()).not.toContain('轮换令牌')
  })

  it('编辑成员拿到打码令牌时不拼完整地址', async () => {
    mocks.role = 'EDITOR'
    mocks.list.mockResolvedValue([{ ...WEBHOOK, token: 'abcd****wxyz' }])
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('服务端返回的入口令牌已打码')
    expect(wrapper.findAll('input[readonly]')[0].element).toBeTruthy()
    expect((wrapper.findAll('input[readonly]')[0].element as HTMLInputElement).value).toBe('')
  })

  it('页面卸载会清理 cron 预览防抖定时器', async () => {
    mocks.list.mockResolvedValue([SCHEDULE])
    const wrapper = await mountView()
    expect(mocks.previewCron).toHaveBeenCalledTimes(1)
    vi.useFakeTimers()
    try {
      const cron = wrapper.find('input[placeholder="0 9 * * *"]')
      await cron.setValue('*/5 * * * *')
      expect(mocks.previewCron).toHaveBeenCalledTimes(1)
      wrapper.unmount()
      await vi.advanceTimersByTimeAsync(1000)
      expect(mocks.previewCron).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }
  })

  it('未发布时提示触发会失败', async () => {
    mocks.detail.mockResolvedValue(detail(false))
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('还没有发布版本')
  })

  it('停用开关把 enabled=false 发给后端', async () => {
    mocks.list.mockResolvedValue([WEBHOOK])
    const wrapper = await mountView()
    const checkbox = wrapper.find('input[type="checkbox"]')
    await checkbox.setValue(false)
    await flushPromises()
    expect(mocks.patch).toHaveBeenCalledWith('tr-1', { enabled: false })
  })

  it('展示 cron 预览、上次档位与下次触发', async () => {
    mocks.list.mockResolvedValue([SCHEDULE])
    const wrapper = await mountView()

    // 预览来自服务端解析：保存前就能确认「这条 cron 接下来跑在哪」
    expect(wrapper.text()).toContain('接下来')
    expect(wrapper.text()).toContain('2026-11-21 09:00')
    expect(wrapper.text()).toContain('Asia/Shanghai')
    // 上次触发区分「真正跑的时间」与「代表哪一档」
    expect(wrapper.text()).toContain('2026-11-20 09:00 档')
    expect(wrapper.text()).toContain('下次 2026-11-21 09:00')
  })

  it('默认选中「只补最近一档」并允许换成补齐', async () => {
    mocks.list.mockResolvedValue([SCHEDULE])
    mocks.patch.mockResolvedValue(SCHEDULE)
    const wrapper = await mountView()
    const radios = wrapper.findAll('input[type="radio"]')
    expect(radios).toHaveLength(3)
    expect((radios[0].element as HTMLInputElement).checked).toBe(true)

    await radios[1].setValue()
    const save = wrapper.findAll('button').find((b) => b.text() === '保存')
    await save!.trigger('click')
    await flushPromises()

    // 策略随 cron 一起保存：用户改的是「这条触发器错过时怎么办」，不是全局设置
    expect(mocks.patch).toHaveBeenCalledWith('tr-2', expect.objectContaining({
      misfirePolicy: 'CATCH_UP_ALL',
    }))
  })

  it('跳过后显示「上次扫描跳过」，不冒充一次触发', async () => {
    mocks.list.mockResolvedValue([{ ...SCHEDULE, lastOutcome: 'SKIP' as const }])
    const wrapper = await mountView()

    // lastFiredAt 原样保留着两天前的时间：跳过没跑，界面就不能说「上次触发」
    expect(wrapper.text()).toContain('上次扫描跳过')
    expect(wrapper.text()).toContain('档（未执行）')
    expect(wrapper.text()).not.toContain('上次触发')
  })

  it('并发上限可改，改的是工作流而不是单条触发器', async () => {
    mocks.list.mockResolvedValue([SCHEDULE])
    const wrapper = await mountView()

    const input = wrapper.find('input[type="number"]')
    expect((input.element as HTMLInputElement).value).toBe('0')
    await input.setValue('3')
    const save = wrapper.findAll('button').find((b) => b.text() === '保存上限')
    await save!.trigger('click')
    await flushPromises()

    // 上限属于整条流水线：定时与 webhook 共用同一个闸门
    expect(mocks.workflowPatch).toHaveBeenCalledWith('wf-1', { maxConcurrent: 3 })
  })

  it('并发上限没改时保存按钮不可点，避免无意义的写请求', async () => {
    mocks.list.mockResolvedValue([SCHEDULE])
    const wrapper = await mountView()

    const save = wrapper.findAll('button').find((b) => b.text() === '保存上限')
    expect((save!.element as HTMLButtonElement).disabled).toBe(true)
  })

  it('list 不回密钥明文时只提示已设置，create 后一次性显示明文', async () => {
    // 后端约定：list 只给 hasSecret，不给 secret 明文
    mocks.list.mockResolvedValue([{ ...WEBHOOK, secret: null }])
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('密钥已设置')
    const secretInput = wrapper.findAll('input[readonly]')[1]
    expect((secretInput.element as HTMLInputElement).value).toBe('')
  })

  it('创建 webhook 后展示一次性返回的密钥明文', async () => {
    mocks.list.mockResolvedValue([])
    mocks.create.mockResolvedValue({ ...WEBHOOK, secret: 'one-time-secret' })
    const wrapper = await mountView()
    // 真实后端 create 同步落库后，list 立即包含新 webhook（只是不再回传 secret 明文）
    mocks.list.mockResolvedValue([{ ...WEBHOOK, secret: null }])
    const create = wrapper.findAll('button').find((b) => b.text() === '创建 Webhook')
    await create!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('请现在复制保存')
    // 输入框显示的是 create 响应里的一次性明文，而不是 list 的空值
    const secretInput = wrapper.findAll('input[readonly]')[1]
    expect((secretInput.element as HTMLInputElement).value).toBe('one-time-secret')
  })

  it('预览失败时把后端原因就地显示', async () => {
    mocks.previewCron.mockRejectedValue(new ApiError({
      status: 409,
      title: 'Conflict',
      detail: 'trigger granularity is one minute: cron seconds field must be 0, got */5',
      code: 'WF-STATE-001',
      traceId: 'trace-10',
    } as never))
    const wrapper = await mountView()

    expect(wrapper.text()).toContain('这条 cron 存不下来')
    expect(wrapper.text()).toContain('seconds field must be 0')
  })

  it('cron 填错时把后端原因显示出来', async () => {
    mocks.create.mockRejectedValue(new ApiError({
      status: 409,
      title: 'Conflict',
      detail: 'invalid cron expression: 0 9 * * 8',
      code: 'WF-STATE-001',
      traceId: 'trace-9',
    } as never))
    const wrapper = await mountView()
    const create = wrapper.findAll('button').find((b) => b.text() === '创建定时触发')
    await create!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('当前状态不允许此操作')
    expect(wrapper.text()).toContain('invalid cron expression: 0 9 * * 8')
  })
})
