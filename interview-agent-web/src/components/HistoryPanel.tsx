import { useState } from 'react'
import ReactMarkdown from 'react-markdown'
import type { HistoryDetail } from '../api/history'

export function HistoryPanel({
  detail,
  onClose,
}: {
  detail: HistoryDetail
  onClose: () => void
}) {
  const [tab, setTab] = useState<'report' | 'plan'>('report')

  const date = detail.createdAt ? new Date(detail.createdAt).toLocaleString() : ''

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-6"
      onClick={onClose}
    >
      <div
        className="flex max-h-[85vh] w-full max-w-3xl flex-col overflow-hidden rounded-xl bg-white text-gray-900 shadow-xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-start justify-between gap-4 border-b border-gray-200 px-5 py-4">
          <div>
            <p className="text-base font-medium text-gray-900">
              {detail.position || '未命名岗位'}
            </p>
            <p className="mt-1 text-xs text-gray-500">
              综合得分 {detail.score ?? '-'} 分 · {date}
            </p>
          </div>
          <button
            onClick={onClose}
            className="rounded-md px-2 py-1 text-sm text-gray-500 hover:bg-gray-100"
          >
            关闭
          </button>
        </div>

        <div className="flex gap-2 border-b border-gray-200 px-5 py-2">
          <button
            onClick={() => setTab('report')}
            className={`rounded-md px-3 py-1 text-sm ${
              tab === 'report' ? 'bg-blue-50 text-blue-700' : 'text-gray-500 hover:bg-gray-50'
            }`}
          >
            评估报告
          </button>
          <button
            onClick={() => setTab('plan')}
            className={`rounded-md px-3 py-1 text-sm ${
              tab === 'plan' ? 'bg-blue-50 text-blue-700' : 'text-gray-500 hover:bg-gray-50'
            }`}
          >
            复习计划
          </button>
        </div>

        <div className="prose prose-sm max-w-none flex-1 overflow-y-auto px-5 py-4 text-sm leading-6 text-gray-800 marker:text-gray-500 [&_h1]:mb-2 [&_h1]:text-lg [&_h1]:font-semibold [&_h2]:mb-2 [&_h2]:mt-4 [&_h2]:text-base [&_h2]:font-semibold [&_h3]:mb-1 [&_h3]:mt-3 [&_h3]:font-medium [&_li]:my-1 [&_p]:my-2 [&_table]:my-2 [&_table]:w-full [&_td]:border [&_td]:border-gray-200 [&_td]:px-2 [&_td]:py-1 [&_th]:border [&_th]:border-gray-200 [&_th]:bg-gray-50 [&_th]:px-2 [&_th]:py-1 [&_th]:text-left">
          {tab === 'report' ? (
            detail.report ? (
              <ReactMarkdown>{detail.report}</ReactMarkdown>
            ) : (
              <p className="text-sm text-gray-500">该记录没有报告内容。</p>
            )
          ) : detail.reviewPlan ? (
            <ReactMarkdown>{detail.reviewPlan}</ReactMarkdown>
          ) : (
            <p className="text-sm text-gray-500">该记录没有复习计划。</p>
          )}
        </div>
      </div>
    </div>
  )
}
