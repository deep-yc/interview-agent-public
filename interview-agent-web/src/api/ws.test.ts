import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { WSClient } from './ws'

/**
 * WebSocket 客户端的心跳与断连决策测试。
 *
 * <p>回归点：服务端有 10 分钟空闲超时，而单题作答上限是 30 分钟。
 * 没有心跳时，用户思考到第 10 分钟会被静默断开，后端把面试判成「用户主动终止」。
 * 这里锁住三件事：25 秒发一次 ping、长时间无下行会主动断开、disconnect 会停掉定时器。
 */

type Listener = ((ev?: unknown) => void) | null

class FakeWebSocket {
  static OPEN = 1
  static instances: FakeWebSocket[] = []

  url: string
  readyState = 0
  sent: string[] = []
  closed = false
  onopen: Listener = null
  onmessage: Listener = null
  onclose: Listener = null
  onerror: Listener = null

  constructor(url: string) {
    this.url = url
    FakeWebSocket.instances.push(this)
  }

  send(data: string) {
    this.sent.push(data)
  }

  close() {
    if (this.closed) return
    this.closed = true
    this.readyState = 3
    this.onclose?.()
  }

  // --- 测试辅助 ---
  simulateOpen() {
    this.readyState = FakeWebSocket.OPEN
    this.onopen?.()
  }

  simulateMessage(payload: unknown) {
    this.onmessage?.({ data: JSON.stringify(payload) })
  }
}

async function connect(): Promise<{ client: WSClient; ws: FakeWebSocket }> {
  const client = new WSClient(
    () => {},
    () => {},
    async () => 'ticket-1',
  )
  client.connect()
  // getTicket 是 async：让微任务跑完，直到 WebSocket 被创建
  for (let i = 0; i < 10 && FakeWebSocket.instances.length === 0; i++) {
    await Promise.resolve()
  }
  const ws = FakeWebSocket.instances[0]
  ws.simulateOpen()
  return { client, ws }
}

describe('WSClient 心跳', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    FakeWebSocket.instances = []
    vi.stubGlobal('WebSocket', FakeWebSocket)
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('建连后每 25 秒发一次 ping', async () => {
    const { ws } = await connect()

    vi.advanceTimersByTime(25_000)
    expect(ws.sent).toContain(JSON.stringify({ type: 'ping' }))

    vi.advanceTimersByTime(25_000)
    const pings = ws.sent.filter((m) => m === JSON.stringify({ type: 'ping' }))
    expect(pings).toHaveLength(2)
  })

  it('超过 75 秒没有任何下行消息时判定僵死并主动断开', async () => {
    const { ws } = await connect()

    vi.advanceTimersByTime(100_000)

    expect(ws.closed).toBe(true)
  })

  it('期间收到过消息（如 pong）则不会被误判为僵死', async () => {
    const { ws } = await connect()

    vi.advanceTimersByTime(60_000)
    ws.simulateMessage({ type: 'pong' })
    vi.advanceTimersByTime(60_000)

    expect(ws.closed).toBe(false)
  })

  it('disconnect 会停掉心跳定时器，不再发 ping', async () => {
    const { client, ws } = await connect()

    client.disconnect()
    vi.advanceTimersByTime(100_000)

    expect(ws.sent).toHaveLength(0)
  })

  it('用一次性票据建连，不带 JWT 到 URL 上', async () => {
    const { ws } = await connect()
    expect(ws.url).toContain('ticket=ticket-1')
    expect(ws.url).not.toContain('token=')
  })
})
