import { afterEach, describe, expect, it, vi } from 'vitest'
import { downloadJsonFile } from '@/utils/download'

describe('downloadJsonFile', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('生成 JSON Blob 并以指定文件名触发下载，随后释放对象 URL', () => {
    class MockBlob {
      readonly parts: unknown[]
      readonly options: BlobPropertyBag | undefined
      constructor(parts: unknown[], options?: BlobPropertyBag) {
        this.parts = parts
        this.options = options
      }
    }
    vi.stubGlobal('Blob', MockBlob)
    const blobs: MockBlob[] = []
    const createObjectURL = vi.fn((blob: MockBlob) => {
      blobs.push(blob)
      return 'blob:mock-url'
    })
    const revokeObjectURL = vi.fn()
    const originalCreate = URL.createObjectURL
    const originalRevoke = URL.revokeObjectURL
    URL.createObjectURL = createObjectURL as unknown as typeof URL.createObjectURL
    URL.revokeObjectURL = revokeObjectURL
    const clicks: HTMLAnchorElement[] = []
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      clicks.push(this)
    })
    vi.useFakeTimers()
    try {
      downloadJsonFile('export.json', { a: 1 })
      expect(createObjectURL).toHaveBeenCalledTimes(1)
      expect(blobs[0].options?.type).toContain('application/json')
      expect(blobs[0].parts).toEqual([JSON.stringify({ a: 1 }, null, 2)])
      expect(clicks).toHaveLength(1)
      expect(clicks[0].download).toBe('export.json')
      expect(clicks[0].href).toBe('blob:mock-url')
      expect(revokeObjectURL).not.toHaveBeenCalled()
      vi.runAllTimers()
      expect(revokeObjectURL).toHaveBeenCalledWith('blob:mock-url')
    } finally {
      vi.useRealTimers()
      clickSpy.mockRestore()
      URL.createObjectURL = originalCreate
      URL.revokeObjectURL = originalRevoke
    }
  })
})
