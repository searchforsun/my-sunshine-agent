// @vitest-environment happy-dom
import { describe, expect, it, beforeEach } from 'vitest'
import { useMessageQueue } from './messageQueue'

/** 入队放行契约：图片-only（空文本 + 图片快照）合法，纯空消息拒绝 */
describe('messageQueue enqueue', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('rejects empty message without images', () => {
    const { enqueue, sizeOf } = useMessageQueue()
    expect(enqueue('conv-1', '   ', { modelName: 'm' })).toBe(false)
    expect(sizeOf('conv-1')).toBe(0)
  })

  it('accepts image-only message (empty text with image snapshot)', () => {
    const { enqueue, peekQueue } = useMessageQueue()
    const ok = enqueue('conv-1', '', { modelName: 'm', imageUrls: ['http://x/a.png'] })
    expect(ok).toBe(true)
    expect(peekQueue('conv-1')?.sendOptions.imageUrls).toEqual(['http://x/a.png'])
  })

  it('accepts plain text message', () => {
    const { enqueue, sizeOf } = useMessageQueue()
    // 独立会话 id：queues 为模块级单例，避免与其他用例的 conv-1 相互污染
    expect(enqueue('conv-isolated', 'hello', { modelName: 'm' })).toBe(true)
    expect(sizeOf('conv-isolated')).toBe(1)
  })
})
