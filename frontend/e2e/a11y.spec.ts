import AxeBuilder from '@axe-core/playwright'
import { expect, test, type Page } from '@playwright/test'

/**
 * Browser-level smoke + axe scan for the core screens
 * (0 serious / critical violations). All API responses are mocked at the
 * network layer, so the run is deterministic and needs no backend.
 */

const TS = '2026-12-17T09:00:00Z'

function envelope(data: unknown) {
  return {
    status: 200,
    contentType: 'application/json',
    body: JSON.stringify({ data }),
  }
}

const ME = {
  userId: 'u-e2e',
  email: 'e2e@example.com',
  displayName: 'E2E',
  memberships: [{ tenantId: 't-1', name: '默认空间', type: 'TEAM', role: 'ADMIN' }],
}

const WORKFLOWS = {
  items: [
    {
      seq: 1,
      id: 'wf-1',
      name: '课程资料问答流水线',
      description: '检索后交给模型总结',
      status: 'PUBLISHED',
      currentVersionId: 'v-1',
      maxConcurrent: 2,
      draftDsl: null,
      draftChecksum: null,
      createdBy: 'u-e2e',
      createdAt: TS,
      updatedAt: TS,
    },
  ],
  nextCursor: null,
}

async function mockApi(page: Page): Promise<void> {
  await page.route('**/api/v1/auth/bootstrap', (route) =>
    route.fulfill(envelope({ demoMode: false, demoAccounts: [] })),
  )
  await page.route('**/api/v1/auth/config', (route) =>
    route.fulfill(envelope({ inviteRegistrationEnabled: true, demoMode: false })),
  )
  await page.route('**/api/v1/auth/login', (route) =>
    route.fulfill(
      envelope({ accessToken: 'e2e-token', tokenType: 'Bearer', expiresIn: 900 }),
    ),
  )
  await page.route('**/api/v1/auth/refresh', (route) =>
    route.fulfill(
      envelope({ accessToken: 'e2e-token', tokenType: 'Bearer', expiresIn: 900 }),
    ),
  )
  await page.route('**/api/v1/auth/me', (route) => route.fulfill(envelope(ME)))
  await page.route('**/api/v1/workflows**', (route) => route.fulfill(envelope(WORKFLOWS)))
}

async function expectNoSeriousViolations(page: Page, context: string): Promise<void> {
  const results = await new AxeBuilder({ page }).analyze()
  const blocking = results.violations.filter(
    (v) => v.impact === 'serious' || v.impact === 'critical',
  )
  const summary = blocking.map((v) => ({
    id: v.id,
    impact: v.impact,
    help: v.help,
    nodes: v.nodes.map((n) => ({ target: n.target, failure: n.failureSummary })),
  }))
  expect(summary, `axe serious/critical violations on ${context}`).toEqual([])
}

test.beforeEach(async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await mockApi(page)
})

test('login page has no serious/critical accessibility violations', async ({ page }) => {
  await page.goto('/login')
  await expect(page.getByRole('heading', { name: /把智能体流程/ })).toBeVisible()
  await expectNoSeriousViolations(page, 'Login')
})

test('sign in and open the workflow catalogue', async ({ page }) => {
  await page.goto('/login')
  await page.getByLabel('邮箱').fill('e2e@example.com')
  await page.getByLabel('密码').fill('e2e-password')
  await page.getByRole('button', { name: /登录/ }).click()

  await expect(page).toHaveURL(/\/workflows$/)
  await expect(page.getByText('课程资料问答流水线')).toBeVisible()
  await expectNoSeriousViolations(page, 'WorkflowList')
})

test('existing session is restored on a direct visit', async ({ page }) => {
  await page.goto('/workflows')
  await expect(page.getByText('课程资料问答流水线')).toBeVisible()
})
