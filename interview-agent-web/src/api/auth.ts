const API_BASE = '/api'

interface AuthResponse {
  token?: string
  username?: string
  error?: string
}

export async function register(username: string, password: string): Promise<AuthResponse> {
  const res = await fetch(`${API_BASE}/register`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
  })
  return res.json()
}

export async function login(username: string, password: string): Promise<AuthResponse> {
  const res = await fetch(`${API_BASE}/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
  })
  return res.json()
}

/**
 * 用登录态换取一张 WebSocket 握手票据（一次性、60 秒有效）。
 * 失败返回 null，调用方负责稍后重试。
 */
export async function fetchWsTicket(token: string): Promise<string | null> {
  try {
    const res = await fetch(`${API_BASE}/ws-ticket`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` },
    })
    if (!res.ok) return null
    const data = (await res.json()) as { ticket?: string }
    return typeof data.ticket === 'string' ? data.ticket : null
  } catch {
    return null
  }
}
