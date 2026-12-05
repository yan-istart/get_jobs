'use client'

import { useDeliveryStatus } from '@/lib/delivery-status'
import type { Platform } from '@/lib/delivery-status'

/** 平台页与顶部监控共用服务端状态，停止请求不会提前显示为已结束。 */
export function usePlatformRunning(platform: Platform) {
  const { statuses, pending, refresh, command } = useDeliveryStatus()
  const status = statuses[platform]
  return {
    isRunning: status?.isRunning === true || pending[platform] === 'start',
    runningForMillis: status?.runningForMillis ?? 0,
    ready: status !== undefined,
    refresh,
    startDelivery: () => command(platform, 'start'),
    stopDelivery: () => command(platform, 'stop'),
  }
}
