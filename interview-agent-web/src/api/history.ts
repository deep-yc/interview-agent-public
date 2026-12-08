const API_BASE = '/api'

export interface HistoryItem {
  sessionId: string
  position: string
  score: number | null
  createdAt: string
}

export interface HistoryDetail extends HistoryItem {
  report: string
  reviewPlan: string
}

function headers(token: string | null): HeadersInit {
  const h: Record<string, string> = { 'Content-Type': 'application/json' }
  if (token) h.Authorization = `Bearer ${token}`
  return h
}

export async function listHistory(token: string | null): Promise<HistoryItem[]> {
  try {
    const res = await fetch(`${API_BASE}/history`, { headers: headers(token) })
    if (!res.ok) return []
    const data = await res.json()
    return Array.isArray(data.items) ? (data.items as HistoryItem[]) : []
  } catch {
    return []
  }
}

export async function getHistory(
  token: string | null,
  sessionId: string,
): Promise<HistoryDetail | null> {
  try {
    const res = await fetch(`${API_BASE}/history/${encodeURIComponent(sessionId)}`, {
      headers: headers(token),
    })
    if (!res.ok) return null
    return (await res.json()) as HistoryDetail
  } catch {
    return null
  }
}
