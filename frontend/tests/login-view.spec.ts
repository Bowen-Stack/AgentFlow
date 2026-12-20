import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import type * as ApiModule from '@/api'
import { ApiError } from '@/api/http'
import LoginView from '@/views/LoginView.vue'

const mocks = vi.hoisted(() => ({
  bootstrap: vi.fn(),
  config: vi.fn(),
  login: vi.fn(),
  register: vi.fn(),
  me: vi.fn(),
  push: vi.fn(),
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    authApi: {
      ...actual.authApi,
      bootstrap: mocks.bootstrap,
      config: mocks.config,
      login: mocks.login,
      register: mocks.register,
      me: mocks.me,
    },
  }
})

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: mocks.push }),
  useRoute: () => ({ query: {} }),
}))

function mountLogin() {
  return mount(LoginView, { global: { plugins: [createPinia()] } })
}

describe('登录页', () => {
  beforeEach(() => {
    mocks.bootstrap.mockReset()
    mocks.config.mockReset()
    mocks.login.mockReset()
    mocks.register.mockReset()
    mocks.me.mockReset()
    mocks.push.mockReset()
    mocks.config.mockResolvedValue({ inviteRegistrationEnabled: false, demoMode: false })
    mocks.bootstrap.mockResolvedValue({ demoMode: false, demoAccounts: [] })
  })

  it('展示后端下发的演示账号，仅填入邮箱并提示口令咨询管理员', async () => {
    mocks.bootstrap.mockResolvedValue({
      demoMode: true,
      demoAccounts: [
        { email: 'admin@agentflow.dev', label: '平台管理员', role: 'ADMIN' },
      ],
    })

    const wrapper = mountLogin()
    await flushPromises()

    const items = wrapper.findAll('.af-login__demo-item')
    expect(items).toHaveLength(1)
    expect(wrapper.text()).toContain('平台管理员')
    expect(wrapper.text()).toContain('admin@agentflow.dev')
    expect(wrapper.text()).toContain('演示口令请咨询管理员')

    await items[0].trigger('click')
    const email = wrapper.find<HTMLInputElement>('#login-email')
    const password = wrapper.find<HTMLInputElement>('#login-password')
    expect(email.element.value).toBe('admin@agentflow.dev')
    expect(password.element.value).toBe('')
  })

  it('演示环境关闭时不渲染账号区块', async () => {
    const wrapper = mountLogin()
    await flushPromises()

    expect(wrapper.find('.af-login__demo').exists()).toBe(false)
  })

  it('bootstrap / config 失败不影响正常登录表单', async () => {
    mocks.bootstrap.mockRejectedValue(new Error('network'))
    mocks.config.mockRejectedValue(new Error('network'))

    const wrapper = mountLogin()
    await flushPromises()

    expect(wrapper.find('#login-email').exists()).toBe(true)
    expect(wrapper.find('.af-login__demo').exists()).toBe(false)
    expect(wrapper.find('.af-login__switch').exists()).toBe(false)
  })

  it('后端不支持注册时不显示邀请码注册入口', async () => {
    const wrapper = mountLogin()
    await flushPromises()

    expect(wrapper.text()).not.toContain('使用邀请码注册')
  })

  it('登录失败时给可读文案，并保留排查信息', async () => {
    mocks.login.mockRejectedValue(
      new ApiError({
        status: 401,
        title: 'Unauthorized',
        detail: 'bad credentials',
        code: 'USR-AUTH-001',
        traceId: 'trace-9',
      } as never),
    )

    const wrapper = mountLogin()
    await flushPromises()

    await wrapper.find('#login-email').setValue('someone@example.com')
    await wrapper.find('#login-password').setValue('wrong-password')
    await wrapper.find('form').trigger('submit')
    await flushPromises()

    const errorBox = wrapper.find('.af-login__error')
    expect(errorBox.exists()).toBe(true)

    // 正文只给人话，机器码与 traceId 收在次要行
    const mainLine = errorBox.find('.af-login__error-main')
    expect(mainLine.text()).toContain('邮箱或密码不正确')
    expect(mainLine.text()).not.toContain('USR-AUTH-001')

    const debugLine = errorBox.find('.af-login__debug')
    expect(debugLine.text()).toContain('USR-AUTH-001')
    expect(debugLine.text()).toContain('trace-9')
  })

  it('支持开放注册时展示入口并在本地校验确认密码', async () => {
    mocks.config.mockResolvedValue({ inviteRegistrationEnabled: true, demoMode: false })
    const wrapper = mountLogin()
    await flushPromises()

    const entry = wrapper.findAll('button').find((b) => b.text() === '使用邀请码注册')
    expect(entry).toBeTruthy()
    await entry!.trigger('click')
    expect(wrapper.find('#register-display-name').exists()).toBe(true)
    expect(wrapper.find('#register-invite-code').exists()).toBe(true)

    await wrapper.find('#login-email').setValue('new@example.com')
    await wrapper.find('#register-display-name').setValue('新用户')
    await wrapper.find('#register-invite-code').setValue('AF-CODE')
    await wrapper.find('#login-password').setValue('password1')
    await wrapper.find('#register-confirm-password').setValue('password2')
    await wrapper.find('form').trigger('submit')
    await flushPromises()

    expect(mocks.register).not.toHaveBeenCalled()
    expect(wrapper.find('.af-login__error').text()).toContain('两次输入的密码不一致')
  })

  it('注册成功调用后端并进入工作台；失败展示后端错误码对应文案', async () => {
    mocks.config.mockResolvedValue({ inviteRegistrationEnabled: true, demoMode: false })
    mocks.register.mockResolvedValueOnce({
      accessToken: 'tok-new', tokenType: 'Bearer', expiresIn: 900,
    })
    mocks.me.mockResolvedValue({
      userId: 'u-new',
      email: 'new@example.com',
      displayName: '新用户',
      memberships: [{ tenantId: 's1', name: 'S1', type: 'SPACE', role: 'EDITOR' }],
    })
    const wrapper = mountLogin()
    await flushPromises()

    await wrapper.findAll('button').find((b) => b.text() === '使用邀请码注册')!.trigger('click')
    await wrapper.find('#login-email').setValue(' new@example.com ')
    await wrapper.find('#register-display-name').setValue(' 新用户 ')
    await wrapper.find('#register-invite-code').setValue(' AF-CODE ')
    await wrapper.find('#login-password').setValue('password1')
    await wrapper.find('#register-confirm-password').setValue('password1')
    await wrapper.find('form').trigger('submit')
    await flushPromises()

    expect(mocks.register).toHaveBeenCalledWith({
      email: 'new@example.com',
      password: 'password1',
      displayName: '新用户',
      inviteCode: 'AF-CODE',
    })
    expect(mocks.me).toHaveBeenCalled()
    expect(mocks.push).toHaveBeenCalledWith('/workflows')

    mocks.register.mockRejectedValueOnce(new ApiError({
      status: 400,
      title: '邀请码无效或已失效',
      detail: 'invite code is invalid or expired',
      code: 'USR-INVITE-001',
      traceId: 'trace-inv',
    } as never))
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.af-login__error-main').text()).toContain('邀请码无效或已失效')
  })
})