import { describe, expect, it } from 'vitest'
import { HISTORY_COALESCE_MS, HISTORY_LIMIT, SnapshotHistory } from '@/dsl/history'

describe('画布撤销 / 重做栈', () => {
  it('reset 后基线状态不会产生撤销步骤', () => {
    const h = new SnapshotHistory()
    h.reset('a')
    expect(h.canUndo).toBe(false)
    expect(h.canRedo).toBe(false)
    expect(h.record('a', 'add')).toBe(false)
    expect(h.canUndo).toBe(false)
  })

  it('离散操作逐步记录，撤销 / 重做在历史间往返', () => {
    const h = new SnapshotHistory()
    h.reset('s0')
    h.record('s1', 'add')
    h.record('s2', 'delete')
    expect(h.canUndo).toBe(true)
    expect(h.undo()).toBe('s1')
    expect(h.undo()).toBe('s0')
    expect(h.undo()).toBeNull()
    expect(h.canRedo).toBe(true)
    expect(h.redo()).toBe('s1')
    expect(h.redo()).toBe('s2')
    expect(h.redo()).toBeNull()
  })

  it('撤销后产生新变更会丢弃重做分支', () => {
    const h = new SnapshotHistory()
    h.reset('s0')
    h.record('s1', 'add')
    h.undo()
    h.record('s2', 'add')
    expect(h.canRedo).toBe(false)
    expect(h.redo()).toBeNull()
  })

  it('连续输入类变更在时间窗口内合并为一步', () => {
    const h = new SnapshotHistory()
    h.reset('s0')
    h.record('s1', 'config', { now: 1000 })
    h.record('s2', 'config', { now: 1000 + HISTORY_COALESCE_MS - 1 })
    // 距上一次修改超过窗口：另起一步
    h.record('s3', 'config', { now: 1000 + HISTORY_COALESCE_MS * 3 })
    expect(h.size).toBe(2)
    expect(h.undo()).toBe('s2')
    expect(h.redo()).toBe('s3')
  })

  it('不同操作类型不合并；forceCoalesce 忽略时间窗口（拖动期间持续合并）', () => {
    const h = new SnapshotHistory()
    h.reset('s0')
    h.record('s1', 'config', { now: 1000 })
    h.record('s2', 'add', { now: 1010 })
    expect(h.size).toBe(2)
    // 拖动位置：无论间隔多久都合并到一步
    h.record('s3', 'move', { now: 2000, forceCoalesce: true })
    h.record('s4', 'move', { now: 9000, forceCoalesce: true })
    expect(h.size).toBe(3)
    expect(h.undo()).toBe('s2')
  })

  it('endCoalesce 后下一次同类修改另起一步', () => {
    const h = new SnapshotHistory()
    h.reset('s0')
    h.record('s1', 'move', { now: 1000, forceCoalesce: true })
    h.endCoalesce()
    h.record('s2', 'move', { now: 1001, forceCoalesce: true })
    expect(h.size).toBe(2)
  })

  it('最多保留固定步数，最早的步骤被丢弃', () => {
    const h = new SnapshotHistory(3)
    h.reset('s0')
    for (let i = 1; i <= 6; i += 1) {
      h.record(`s${i}`, 'add', { now: i * 1000 })
    }
    expect(h.size).toBe(3)
    expect(h.undo()).toBe('s5')
    expect(h.undo()).toBe('s4')
    expect(h.undo()).toBe('s3')
    expect(h.undo()).toBeNull()
    expect(HISTORY_LIMIT).toBeGreaterThanOrEqual(3)
  })
})