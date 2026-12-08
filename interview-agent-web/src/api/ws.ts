import type { ClientMessage, ServerMessage } from '../types/message'

/** 每次建连前调用一次：用 JWT 换一张一次性握手票据。 */
type TicketProvider = () => Promise<string | null>

/**
 * WebSocket 客户端。
 *
 * 鉴权方式：不再把 JWT 拼在 URL 上（会被代理日志、浏览器历史记录留下），
 * 而是每次建连前用 Bearer Token 调 /api/ws-ticket 换取 60 秒有效的一次性票据，
 * 服务端握手时消费并作废。断线重连会自动换新票据。
 */
export class WSClient {
  /** 心跳间隔：25 秒一次 ping，远小于服务端 10 分钟的空闲超时。 */
  private static readonly HEARTBEAT_INTERVAL_MS = 25_000
  /** 超过 3 个心跳周期没有任何下行消息，判定连接已僵死（代理超时 / NAT 回收），主动断开重连。 */
  private static readonly HEARTBEAT_TIMEOUT_MS = 75_000

  private ws: WebSocket | null = null
  private readonly onMessage: (msg: ServerMessage) => void
  private readonly onStatusChange: (connected: boolean) => void
  private readonly getTicket: TicketProvider
  private reconnectTimer: number | null = null
  private heartbeatTimer: number | null = null
  private lastMessageAt = 0
  private stopped = false
  private connecting = false

  constructor(
    onMessage: (msg: ServerMessage) => void,
    onStatusChange: (connected: boolean) => void,
    getTicket: TicketProvider,
  ) {
    this.onMessage = onMessage
    this.onStatusChange = onStatusChange
    this.getTicket = getTicket
  }

  connect() {
    this.stopped = false
    void this.open()
  }

  private async open() {
    if (this.stopped || this.connecting) return
    this.connecting = true

    try {
      const ticket = await this.getTicket()
      if (this.stopped) return
      if (!ticket) {
        this.onStatusChange(false)
        this.scheduleReconnect()
        return
      }

      const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
      const url = `${protocol}//${window.location.host}/ws?ticket=${encodeURIComponent(ticket)}`
      const ws = new WebSocket(url)
      this.ws = ws

      ws.onopen = () => {
        this.clearReconnect()
        this.lastMessageAt = Date.now()
        this.startHeartbeat()
        this.onStatusChange(true)
      }

      ws.onmessage = (event) => {
        // 任何下行消息都算连接活跃（pong 本身就是心跳应答）
        this.lastMessageAt = Date.now()
        try {
          this.onMessage(JSON.parse(event.data) as ServerMessage)
        } catch {
          // 忽略无法解析的消息，避免一条脏数据打断整个连接
        }
      }

      ws.onclose = () => {
        this.stopHeartbeat()
        this.onStatusChange(false)
        if (!this.stopped) this.scheduleReconnect()
      }

      ws.onerror = () => {
        ws.close()
      }
    } catch {
      this.onStatusChange(false)
      this.scheduleReconnect()
    } finally {
      this.connecting = false
    }
  }

  /**
   * 心跳：面试等待作答时两端可以长时间没有业务报文，而服务端有 10 分钟空闲超时。
   * 不心跳的话，用户在思考到第 10 分钟时会被 Tomcat 静默断开，
   * 后端收到 close 后会把面试判成「用户主动终止」——用户看到的是「面试莫名结束」。
   */
  private startHeartbeat() {
    this.stopHeartbeat()
    this.heartbeatTimer = window.setInterval(() => {
      const ws = this.ws
      if (!ws || ws.readyState !== WebSocket.OPEN) return
      if (Date.now() - this.lastMessageAt > WSClient.HEARTBEAT_TIMEOUT_MS) {
        // 连接已僵死（半开连接），主动关闭以触发重连逻辑
        ws.close()
        return
      }
      ws.send(JSON.stringify({ type: 'ping' } satisfies ClientMessage))
    }, WSClient.HEARTBEAT_INTERVAL_MS)
  }

  private stopHeartbeat() {
    if (this.heartbeatTimer !== null) {
      clearInterval(this.heartbeatTimer)
      this.heartbeatTimer = null
    }
  }

  private scheduleReconnect() {
    if (this.stopped || this.reconnectTimer !== null) return
    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null
      void this.open()
    }, 3000)
  }

  private clearReconnect() {
    if (this.reconnectTimer !== null) {
      clearTimeout(this.reconnectTimer)
      this.reconnectTimer = null
    }
  }

  send(msg: ClientMessage) {
    if (this.ws?.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify(msg))
    }
  }

  disconnect() {
    this.stopped = true
    this.stopHeartbeat()
    this.clearReconnect()
    this.ws?.close()
    this.ws = null
  }
}
