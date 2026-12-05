'use client'

import { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { API_BASE } from '@/lib/api'
import { createSSEWithBackoff } from '@/lib/sse'

export const platforms = ['boss', 'liepin', '51job', 'zhilian'] as const
export type Platform = typeof platforms[number]
export type DeliveryState = 'idle' | 'starting' | 'running' | 'stopping' | 'completed' | 'stopped' | 'failed'
export type DeliveryLog = { type: string; message: string; timestamp: number }
export type DeliveryStatus = {
  platform: Platform
  state: DeliveryState
  isRunning: boolean
  isLoggedIn: boolean
  message: string
  current: number | null
  total: number | null
  runningForMillis: number
  logs: DeliveryLog[]
}
type Connection = 'connecting' | 'live' | 'polling' | 'offline'
type DeliveryContextValue = {
  statuses: Partial<Record<Platform, DeliveryStatus>>
  pending: Partial<Record<Platform, 'start' | 'stop'>>
  errors: Partial<Record<Platform, string>>
  connection: Connection
  refresh: () => Promise<void>
  command: (platform: Platform, action: 'start' | 'stop') => Promise<void>
}
const DeliveryContext = createContext<DeliveryContextValue | null>(null)

/** 校验服务端快照，拒绝缺少平台或字段不完整的数据。 */
function parseStatuses(value: unknown): Partial<Record<Platform, DeliveryStatus>> {
  if (!Array.isArray(value) || value.length !== platforms.length) throw new Error('投递状态格式异常')
  const result: Partial<Record<Platform, DeliveryStatus>> = {}
  const states: string[] = ['idle', 'starting', 'running', 'stopping', 'completed', 'stopped', 'failed']
  for (const item of value) {
    if (!item || typeof item !== 'object' || !platforms.includes(item.platform) ||
      !states.includes(item.state) || typeof item.isRunning !== 'boolean' ||
      typeof item.isLoggedIn !== 'boolean' || typeof item.message !== 'string' ||
      typeof item.runningForMillis !== 'number' || !Number.isFinite(item.runningForMillis) ||
      ![item.current, item.total].every(n => n === null || (typeof n === 'number' && Number.isFinite(n))) ||
      !Array.isArray(item.logs) || item.logs.length > 100 ||
      !item.logs.every((entry: unknown) => entry !== null && typeof entry === 'object' &&
        'message' in entry && typeof entry.message === 'string' &&
        'type' in entry && typeof entry.type === 'string' &&
        'timestamp' in entry && typeof entry.timestamp === 'number')) {
      throw new Error('投递状态格式异常')
    }
    const status = item as DeliveryStatus
    if (result[status.platform]) throw new Error('投递状态平台重复')
    result[status.platform] = status
  }
  return result
}

/** 全站共享一个状态流；切换平台不会丢失进度或重复建立连接。 */
export function DeliveryStatusProvider({ children }: { children: ReactNode }) {
  const [statuses, setStatuses] = useState<DeliveryContextValue['statuses']>({})
  const [pending, setPending] = useState<DeliveryContextValue['pending']>({})
  const [errors, setErrors] = useState<DeliveryContextValue['errors']>({})
  const [connection, setConnection] = useState<Connection>('connecting')
  const busy = useRef(new Set<Platform>())
  const live = useRef(false)
  const active = useRef(false)
  const requests = useRef(new Set<AbortController>())
  const requestVersion = useRef(0)
  const lastEventAt = useRef(0)

  const refresh = useCallback(async () => {
    const version = ++requestVersion.current
    const controller = new AbortController()
    requests.current.add(controller)
    const timeout = window.setTimeout(() => controller.abort(), 5000)
    try {
      const response = await fetch(`${API_BASE}/api/delivery/status`, { cache: 'no-store', signal: controller.signal })
      if (!response.ok) throw new Error('无法读取投递状态')
      const data = parseStatuses(await response.json())
      if (active.current && version === requestVersion.current) {
        setStatuses(data)
        if (!live.current) setConnection('polling')
      }
    } catch {
      if (active.current && !live.current) setConnection('offline')
    } finally {
      window.clearTimeout(timeout)
      requests.current.delete(controller)
    }
  }, [])

  useEffect(() => {
    active.current = true
    const ownedRequests = requests.current
    void refresh()
    const stream = createSSEWithBackoff(`${API_BASE}/api/delivery/stream`, {
      listeners: [{
        name: 'status',
        handler: event => {
          try {
            const data = parseStatuses(JSON.parse(event.data))
            if (!active.current) return
            // 防止更早发出的补偿查询覆盖新收到的状态。
            requestVersion.current++
            lastEventAt.current = Date.now()
            live.current = true
            setStatuses(data)
            setConnection('live')
          } catch {
            live.current = false
            setConnection('offline')
            void refresh()
          }
        },
      }],
      onError: () => {
        if (!active.current) return
        live.current = false
        setConnection('connecting')
        void refresh()
      },
    })
    const timer = window.setInterval(() => {
      if (Date.now() - lastEventAt.current > 5000) live.current = false
      if (!live.current) void refresh()
    }, 3000)
    const restore = () => { if (document.visibilityState === 'visible') void refresh() }
    document.addEventListener('visibilitychange', restore)
    return () => {
      active.current = false
      live.current = false
      stream.close()
      window.clearInterval(timer)
      document.removeEventListener('visibilitychange', restore)
      ownedRequests.forEach(controller => controller.abort())
      ownedRequests.clear()
    }
  }, [refresh])

  const command = useCallback(async (platform: Platform, action: 'start' | 'stop') => {
    if (busy.current.has(platform)) return
    busy.current.add(platform)
    setPending(previous => ({ ...previous, [platform]: action }))
    setErrors(previous => ({ ...previous, [platform]: '' }))
    const controller = new AbortController()
    requests.current.add(controller)
    const timeout = window.setTimeout(() => controller.abort(), 10000)
    try {
      const response = await fetch(`${API_BASE}/api/${platform}/${action}`, { method: 'POST', signal: controller.signal })
      const result: unknown = await response.json()
      if (!response.ok || !result || typeof result !== 'object' || !('success' in result) || result.success !== true) {
        const message = result && typeof result === 'object' && 'message' in result && typeof result.message === 'string'
          ? result.message : '操作未成功，请重试'
        throw new Error(message)
      }
    } catch (error) {
      if (active.current) setErrors(previous => ({ ...previous, [platform]: error instanceof Error && error.name !== 'AbortError'
        ? error.message : '请求超时，正在核对后台状态，请勿重复操作' }))
    } finally {
      window.clearTimeout(timeout)
      requests.current.delete(controller)
      await refresh()
      busy.current.delete(platform)
      if (active.current) setPending(previous => ({ ...previous, [platform]: undefined }))
    }
  }, [refresh])

  return <DeliveryContext.Provider value={{ statuses, pending, errors, connection, refresh, command }}>{children}</DeliveryContext.Provider>
}

/** 读取共享状态，必须在全站状态提供者内使用。 */
export function useDeliveryStatus() {
  const context = useContext(DeliveryContext)
  if (!context) throw new Error('缺少投递状态提供者')
  return context
}
