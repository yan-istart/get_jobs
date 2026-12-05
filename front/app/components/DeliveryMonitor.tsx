'use client'

import Link from 'next/link'
import { platforms, useDeliveryStatus } from '@/lib/delivery-status'
import type { DeliveryState, Platform } from '@/lib/delivery-status'

const names: Record<Platform, string> = { boss: 'Boss直聘', liepin: '猎聘', '51job': '51job', zhilian: '智联招聘' }
const labels: Record<DeliveryState, string> = {
  idle: '未开始', starting: '启动中', running: '投递中', stopping: '停止中', completed: '已完成', stopped: '已停止', failed: '失败',
}
const colors: Record<DeliveryState, string> = {
  idle: 'bg-slate-100 text-slate-700 dark:bg-slate-800 dark:text-slate-200',
  starting: 'bg-blue-100 text-blue-800 dark:bg-blue-950 dark:text-blue-200',
  running: 'bg-emerald-100 text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200',
  stopping: 'bg-amber-100 text-amber-800 dark:bg-amber-950 dark:text-amber-200',
  completed: 'bg-emerald-100 text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200',
  stopped: 'bg-slate-100 text-slate-700 dark:bg-slate-800 dark:text-slate-200',
  failed: 'bg-red-100 text-red-800 dark:bg-red-950 dark:text-red-200',
}

/** 全站可见的四平台独立投递控制与实时进度。 */
export default function DeliveryMonitor() {
  const { statuses, connection, pending, errors, command } = useDeliveryStatus()
  const connectionLabel = { connecting: '正在连接状态流', live: '实时更新 · 每秒同步', polling: '状态流重连中 · 定时同步', offline: '连接中断 · 状态可能已过期' }[connection]
  const summary = platforms.map(platform => `${names[platform]}：${statuses[platform] ? labels[statuses[platform]!.state] : '等待同步'}`).join('；')

  return (
    <section aria-labelledby="delivery-monitor-title" className="mb-8 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm dark:border-slate-700 dark:bg-slate-900">
      <div className="mb-4 flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 id="delivery-monitor-title" className="text-lg font-semibold text-slate-900 dark:text-slate-100">投递状态</h2>
          <p className="mt-1 text-sm text-slate-600 dark:text-slate-300">各平台可同时投递、分别停止；开始前请在对应窗口登录并保存配置。</p>
        </div>
        <p role="status" className="text-xs text-slate-600 dark:text-slate-300">{connectionLabel}</p>
      </div>
      <p className="sr-only" aria-live="polite" aria-atomic="true">{summary}</p>
      <div className="grid grid-cols-1 gap-3 md:grid-cols-2 xl:grid-cols-4">
        {platforms.map(platform => {
          const status = statuses[platform]
          const state = status?.state
          const action = pending[platform]
          const busy = status?.isRunning || action === 'start'
          const stopping = state === 'stopping' || action === 'stop'
          const unavailable = !status || connection === 'offline' || connection === 'connecting'
          return (
            <article key={platform} aria-label={names[platform]} className="min-w-0 rounded-xl border border-slate-200 p-4 dark:border-slate-700">
              <div className="flex items-center justify-between gap-2">
                <Link href={`/${platform}`} className="font-semibold text-slate-900 underline-offset-4 hover:underline dark:text-slate-100">{names[platform]}</Link>
                <span className={`rounded-full px-2 py-1 text-xs font-medium ${state ? colors[state] : colors.idle}`}>{state ? labels[state] : '等待同步'}</span>
              </div>
              <p className="mt-2 text-xs text-slate-600 dark:text-slate-300">{status ? (status.isLoggedIn ? '已登录' : '未登录，请先扫码') : '正在读取状态'}{status && status.runningForMillis > 0 ? ` · ${Math.floor(status.runningForMillis / 60000)}分${Math.floor(status.runningForMillis / 1000) % 60}秒` : ''}</p>
              <p className="mt-3 min-h-10 break-words text-sm text-slate-700 dark:text-slate-200">{status?.message ?? '等待后台同步投递进度'}</p>
              {status?.current !== null && status?.current !== undefined && (
                <p className="mt-2 text-xs text-slate-600 dark:text-slate-300">已处理 {status.current}{status.total !== null && status.total > 0 ? ` / ${status.total}` : ''}（处理进度）</p>
              )}
              <button type="button" disabled={unavailable || !!action || stopping || (!busy && !status?.isLoggedIn)}
                onClick={() => void command(platform, busy ? 'stop' : 'start')}
                aria-label={`${stopping ? '正在停止' : busy ? '停止投递' : '开始投递'} ${names[platform]}`}
                className={`mt-3 min-h-9 w-full rounded-lg px-3 py-2 text-sm font-medium text-white disabled:cursor-not-allowed disabled:opacity-50 ${busy ? 'bg-rose-600 hover:bg-rose-700' : 'bg-teal-700 hover:bg-teal-800'}`}>
                {stopping ? '正在停止…' : action === 'start' ? '正在启动…' : busy ? '停止投递' : '开始投递'}
              </button>
              {errors[platform] && <p role="alert" className="mt-2 break-words text-sm text-red-700 dark:text-red-300">{errors[platform]}</p>}
              {!!status?.logs.length && (
                <details className="mt-3 text-xs text-slate-600 dark:text-slate-300">
                  <summary className="cursor-pointer py-1">最近进度（{status.logs.length} 条）</summary>
                  <ol className="mt-2 max-h-48 space-y-2 overflow-y-auto break-words" aria-label={`${names[platform]}最近进度`}>
                    {status.logs.map((entry, index) => <li key={`${entry.timestamp}-${index}`} className={entry.type === 'error' ? 'text-red-700 dark:text-red-300' : ''}>
                      <time>{new Date(entry.timestamp).toLocaleTimeString('zh-CN', { hour12: false })}</time> {entry.message}
                    </li>)}
                  </ol>
                </details>
              )}
            </article>
          )
        })}
      </div>
    </section>
  )
}
