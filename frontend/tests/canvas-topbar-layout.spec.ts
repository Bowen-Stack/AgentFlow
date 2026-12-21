/** 画布顶栏在 1440 / 1600 等较窄桌面宽度下不把按钮挤成竖排：
 * 顶栏是单行横向滚动容器，子项与按钮不收缩、文字不换行（jsdom 不做布局计算，
 * 这里按源码里的 CSS 规则做契约断言）。 */

import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const SOURCE = readFileSync(
  resolve(__dirname, '..', 'src', 'views', 'CanvasEditorView.vue'),
  'utf8',
).replace(/\/\*[\s\S]*?\*\//g, '')

/** 提取所有顶层/嵌套的简单规则块（选择器 → 声明体）。 */
function ruleBlocks(selector: string): string[] {
  const blocks: string[] = []
  const pattern = /([^{}]+)\{([^{}]*)\}/g
  for (const match of SOURCE.matchAll(pattern)) {
    const selectors = match[1]
      .split(',')
      .map((sel) => sel.trim().replace(/\s+/g, ' '))
    if (selectors.includes(selector)) blocks.push(match[2].trim())
  }
  return blocks
}

describe('画布顶栏布局', () => {
  it('顶栏保持单行并允许横向滚动，而不是收缩换行', () => {
    const blocks = ruleBlocks('.af-canvas-topbar')
    expect(blocks.length).toBeGreaterThanOrEqual(1)
    const base = blocks[0]
    expect(base).toContain('flex-wrap: nowrap')
    expect(base).toContain('overflow-x: auto')
    expect(base).toContain('white-space: nowrap')
  })

  it('顶栏子项与按钮不收缩、文字不换行', () => {
    expect(ruleBlocks('.af-canvas-topbar > :not(.af-spacer)')[0])
      .toContain('flex-shrink: 0')
    const buttons = ruleBlocks('.af-canvas-topbar .af-btn')[0]
    expect(buttons).toContain('flex-shrink: 0')
    expect(buttons).toContain('white-space: nowrap')
  })

  it('900px 以下的窄屏模式仍保留换行排列', () => {
    const blocks = ruleBlocks('.af-canvas-topbar')
    expect(blocks.some((block) => block.includes('flex-wrap: wrap'))).toBe(true)
  })
})
