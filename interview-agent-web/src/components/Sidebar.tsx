import { useCallback, useEffect, useState } from 'react'
import { useChatStore } from '../store/chatStore'
import { useAuthStore } from '../store/authStore'
import { getHistory, listHistory, type HistoryDetail, type HistoryItem } from '../api/history'
import { HistoryPanel } from './HistoryPanel'

export function Sidebar() {
  const clearMessages = useChatStore((s) => s.clearMessages)
  const connected = useChatStore((s) => s.connected)
  const messages = useChatStore((s) => s.messages)
  const username = useAuthStore((s) => s.username)
  const token = useAuthStore((s) => s.token)
  const logout = useAuthStore((s) => s.logout)

  const [items, setItems] = useState<HistoryItem[]>([])
  const [detail, setDetail] = useState<HistoryDetail | null>(null)
  const [loading, setLoading] = useState(false)

  const refresh = useCallback(async () => {
    if (!token) return
    setLoading(true)
    try {
      setItems(await listHistory(token))
    } finally {
      setLoading(false)
    }
  }, [token])

  // 进入页面时加载一次；对话推进时（面试结束会推送 report / review_plan）自动刷新
  useEffect(() => {
    void refresh()
  }, [refresh, messages.length])

  const openDetail = async (sessionId: string) => {
    const d = await getHistory(token, sessionId)
    if (d) setDetail(d)
  }

  return (
    <div className="flex h-screen w-64 flex-col bg-gray-900 text-white">
      <div className="border-b border-gray-700 p-4">
        <h1 className="text-lg font-bold">InterviewAgent</h1>
        <p className="mt-1 text-xs text-gray-400">AI 模拟面试系统</p>
      </div>

      <div className="p-3">
        <button
          onClick={clearMessages}
          className="w-full rounded-lg border border-gray-600 px-4 py-2 text-sm transition hover:bg-gray-800"
        >
          + 新建对话
        </button>
      </div>

      <div className="flex-1 overflow-y-auto p-3">
        <div className="flex items-center justify-between px-2">
          <p className="text-xs text-gray-500">历史面试记录</p>
          <button
            onClick={() => void refresh()}
            className="text-xs text-gray-500 transition hover:text-gray-300"
            title="刷新"
          >
            {loading ? '加载中' : '刷新'}
          </button>
        </div>

        {!loading && items.length === 0 && (
          <p className="px-2 pt-3 text-xs text-gray-600">还没有面试记录</p>
        )}

        <div className="mt-2 space-y-1">
          {items.map((it) => (
            <button
              key={it.sessionId}
              onClick={() => void openDetail(it.sessionId)}
              className="w-full rounded-lg px-2 py-2 text-left transition hover:bg-gray-800"
            >
              <span className="block truncate text-sm text-gray-200">
                {it.position || '未命名岗位'}
              </span>
              <span className="mt-0.5 block text-xs text-gray-500">
                {it.score != null ? `${it.score} 分` : '无评分'}
                {it.createdAt
                  ? ` · ${new Date(it.createdAt).toLocaleDateString()}`
                  : ''}
              </span>
            </button>
          ))}
        </div>
      </div>

      <div className="space-y-2 border-t border-gray-700 p-3">
        <div className="flex items-center gap-2 text-xs">
          <span
            className={`h-2 w-2 rounded-full ${connected ? 'bg-green-500' : 'bg-red-500'}`}
          />
          <span className="text-gray-400">{connected ? '已连接' : '未连接'}</span>
        </div>
        {username && (
          <div className="flex items-center justify-between text-xs">
            <span className="text-gray-300">{username}</span>
            <button onClick={logout} className="text-gray-500 transition hover:text-red-400">
              退出
            </button>
          </div>
        )}
      </div>

      {detail && <HistoryPanel detail={detail} onClose={() => setDetail(null)} />}
    </div>
  )
}
