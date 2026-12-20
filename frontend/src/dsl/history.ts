/** 画布撤销 / 重做栈：纯数据、不依赖 Vue 与 DOM，便于单测。
 *
 * 快照由调用方序列化成字符串（当前层图 + 变量 + defaults + 子图路径）。
 * 连续输入类修改（配置逐字输入、拖动节点）在短时间窗口内合并为一步，
 * 避免一次输入产生几十个撤销步骤；离散操作（增删节点 / 连线）始终单独成步。
 */

export const HISTORY_LIMIT = 50
export const HISTORY_COALESCE_MS = 600
/** 可合并的连续操作类型。 */
export const COALESCE_KINDS = new Set(['config', 'variables', 'move', 'branch'])

export interface HistoryRecordOptions {
  /** 忽略时间窗口，强制与上一条同类操作合并（拖动期间持续为 true）。 */
  forceCoalesce?: boolean
  /** 当前时间戳，测试可注入。 */
  now?: number
}

export class SnapshotHistory {
  private past: string[] = []
  private future: string[] = []
  private current: string | null = null
  private lastKind: string | null = null
  private lastAt = 0

  constructor(private readonly limit = HISTORY_LIMIT) {}

  get canUndo(): boolean {
    return this.past.length > 0
  }

  get canRedo(): boolean {
    return this.future.length > 0
  }

  get size(): number {
    return this.past.length
  }

  get snapshot(): string | null {
    return this.current
  }

  /** 初始装载或重新加载服务端草稿：清空历史，把当前状态作为基线。 */
  reset(snapshot: string): void {
    this.past = []
    this.future = []
    this.current = snapshot
    this.lastKind = null
    this.lastAt = 0
  }

  /**
   * 记录一次变更后的状态。与当前状态相同则忽略并返回 false。
   * 新的变更会丢弃重做分支。
   */
  record(snapshot: string, kind: string, options: HistoryRecordOptions = {}): boolean {
    if (this.current === null) {
      this.current = snapshot
      return false
    }
    if (snapshot === this.current) return false
    const now = options.now ?? Date.now()
    const mergeable = COALESCE_KINDS.has(kind)
    const coalesce =
      this.lastKind === kind &&
      mergeable &&
      (options.forceCoalesce === true || now - this.lastAt <= HISTORY_COALESCE_MS)
    if (!coalesce) {
      this.past.push(this.current)
      if (this.past.length > this.limit) this.past.shift()
      this.future = []
    }
    this.current = snapshot
    this.lastKind = kind
    this.lastAt = now
    return true
  }

  /** 结束当前合并窗口：下一次修改一定另起一步（例如拖动结束）。 */
  endCoalesce(): void {
    this.lastKind = null
    this.lastAt = 0
  }

  undo(): string | null {
    const prev = this.past.pop()
    if (prev === undefined || this.current === null) return null
    this.future.unshift(this.current)
    this.current = prev
    this.endCoalesce()
    return prev
  }

  redo(): string | null {
    const next = this.future.shift()
    if (next === undefined || this.current === null) return null
    this.past.push(this.current)
    if (this.past.length > this.limit) this.past.shift()
    this.current = next
    this.endCoalesce()
    return next
  }
}