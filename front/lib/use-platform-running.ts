'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { API_BASE } from '@/lib/api'

/**
 * 轮询平台任务状态。
 *
 * 之前每个页面的“是否正在投递”只存在本地 state 里：切到别的平台再切回来，
 * state 归零，按钮会显示“开始投递”，但后端任务其实还在跑。
 * 这里统一从 /api/{platform}/status 恢复真实状态，并定时刷新（任务自然结束也能同步）。
 */
export function usePlatformRunning(platform: string, pollInterval = 3000) {
  const [isRunning, setIsRunning] = useState(false)
  const [runningForMillis, setRunningForMillis] = useState(0)
  const [ready, setReady] = useState(false)

  const mountedRef = useRef(true)
  const inFlightRef = useRef(false)

  const refresh = useCallback(async () => {
    if (inFlightRef.current) return
    inFlightRef.current = true
    try {
      const response = await fetch(`${API_BASE}/api/${platform}/status`, {
        cache: 'no-store',
      })
      if (!response.ok) return
      const data = await response.json()
      if (!mountedRef.current) return
      setIsRunning(Boolean(data.isRunning))
      setRunningForMillis(Number(data.runningForMillis) || 0)
    } catch {
      // 后端暂时不可达时保留上一次状态，下一轮继续尝试
    } finally {
      inFlightRef.current = false
      if (mountedRef.current) setReady(true)
    }
  }, [platform])

  useEffect(() => {
    mountedRef.current = true
    refresh()
    const timer = window.setInterval(refresh, pollInterval)
    return () => {
      mountedRef.current = false
      window.clearInterval(timer)
    }
  }, [refresh, pollInterval])

  return { isRunning, setIsRunning, runningForMillis, refresh, ready }
}
