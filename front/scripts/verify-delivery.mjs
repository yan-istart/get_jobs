/**
 * 真实浏览器中的投递面板回归，后端为受控 HTTP/SSE 夹具，不连接招聘网站。
 * 先执行 npm run build，再在仓库根执行 node front/scripts/verify-delivery.mjs。
 */
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { readFile, mkdir } from 'node:fs/promises'
import { resolve, extname, join } from 'node:path'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const { chromium } = require('../../build/patchright-driver/package/index.js')
const root = resolve(import.meta.dirname, '../out')
const evidence = process.env.DELIVERY_TEST_OUTPUT || '/tmp/getjobs-delivery-browser'
await mkdir(evidence, { recursive: true })
const platforms = ['boss', 'liepin', '51job', 'zhilian']
const statuses = platforms.map(platform => ({ platform, state: 'idle', isRunning: false,
  isLoggedIn: true, message: '尚未开始投递', current: null, total: null, runningForMillis: 0, logs: [] }))
const streams = new Set()
let streamEnabled = true
let snapshotEnabled = true
const received = []
const snapshot = () => JSON.stringify(statuses)
const publish = () => { for (const response of streams) response.write(`event:status\ndata:${snapshot()}\n\n`) }
const backend = createServer((request, response) => {
  response.setHeader('Access-Control-Allow-Origin', '*')
  const path = new URL(request.url, 'http://localhost').pathname
  if (path === '/api/delivery/stream') {
    if (!streamEnabled) { response.writeHead(503); response.end(); return }
    response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' })
    streams.add(response)
    publish()
    request.on('close', () => streams.delete(response))
    return
  }
  response.setHeader('Content-Type', 'application/json')
  if (path === '/api/delivery/status') {
    if (!snapshotEnabled) response.writeHead(503)
    response.end(snapshotEnabled ? snapshot() : '{}')
    return
  }
  const match = path.match(/^\/api\/(boss|liepin|51job|zhilian)\/(start|stop)$/)
  if (match) {
    received.push(`${match[1]}/${match[2]}`)
    const status = statuses.find(item => item.platform === match[1])
    if (match[1] === 'zhilian') { response.writeHead(400); response.end(JSON.stringify({ success: false, message: '请先登录智联招聘' })); return }
    status.state = match[2] === 'start' ? 'running' : 'stopping'
    status.isRunning = true
    status.message = match[2] === 'start' ? '正在处理职位' : '等待后台实际退出'
    if (match[2] === 'start') {
      status.current = 3
      status.total = 10
      status.logs = [{ type: 'info', message: '正在处理职位', timestamp: 1796466000000 }]
    }
    response.end(JSON.stringify({ success: true }))
    publish()
    return
  }
  response.end('{}')
})
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.ico': 'image/x-icon' }
const frontend = createServer(async (request, response) => {
  try {
    const path = decodeURIComponent(new URL(request.url, 'http://localhost').pathname)
    const target = resolve(root, `.${path === '/' ? '/index.html' : extname(path) ? path : `${path}.html`}`)
    if (!target.startsWith(`${root}/`)) { response.writeHead(403); response.end(); return }
    response.setHeader('Content-Type', mime[extname(target)] || 'application/octet-stream')
    response.end(await readFile(target))
  } catch { response.writeHead(404); response.end() }
})
await new Promise(resolve => backend.listen(0, '127.0.0.1', resolve))
await new Promise(resolve => frontend.listen(0, '127.0.0.1', resolve))
const backendURL = `http://127.0.0.1:${backend.address().port}`
const frontendURL = `http://127.0.0.1:${frontend.address().port}`
const browser = await chromium.launch({ headless: true, executablePath: process.env.BOSS_TEST_CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } })
const page = await context.newPage()
const pageErrors = []
page.on('pageerror', error => pageErrors.push(error.message))
const heartbeat = setInterval(publish, 1000)
async function expectText(locator, expected) {
  await locator.filter({ hasText: expected }).waitFor({ timeout: 15000 })
}
try {
  await page.route('http://localhost:9527/**', route => route.continue({ url: `${backendURL}${new URL(route.request().url()).pathname}` }))
  await page.goto(`${frontendURL}/liepin`)
  const monitor = page.getByRole('region', { name: '投递状态' })
  await expectText(monitor.getByRole('status'), '实时更新')
  const boss = monitor.getByRole('article', { name: 'Boss直聘', exact: true })
  const liepin = monitor.getByRole('article', { name: '猎聘', exact: true })
  await boss.getByRole('button', { name: '开始投递 Boss直聘', exact: true }).click()
  await expectText(boss, '投递中')
  await liepin.getByRole('button', { name: '开始投递 猎聘', exact: true }).click()
  await expectText(liepin, '投递中')
  await boss.getByRole('button', { name: '停止投递 Boss直聘', exact: true }).click()
  await expectText(boss, '停止中')
  assert.equal(await boss.getByRole('button', { name: '正在停止 Boss直聘' }).isDisabled(), true)
  await expectText(liepin, '投递中')
  assert.deepEqual(received, ['boss/start', 'liepin/start', 'boss/stop'])
  await page.reload()
  await expectText(boss, '停止中')
  await expectText(liepin, '投递中')
  await boss.getByRole('link', { name: 'Boss直聘', exact: true }).click()
  await page.waitForURL('**/boss')
  await expectText(boss, '停止中')
  await liepin.getByRole('link', { name: '猎聘', exact: true }).click()
  await page.waitForURL('**/liepin')
  await expectText(liepin, '投递中')
  await monitor.getByRole('article', { name: '智联招聘', exact: true }).getByRole('button').click()
  await expectText(monitor.getByRole('alert'), '请先登录智联招聘')
  statuses[0].state = 'stopped'
  statuses[0].isRunning = false
  statuses[0].message = '投递任务已停止'
  publish()
  await expectText(boss, '已停止')
  await boss.getByText('最近进度（1 条）', { exact: true }).click()
  await expectText(boss.getByRole('list'), '正在处理职位')
  await page.waitForFunction(() => getComputedStyle(document.querySelector('nav').parentElement).opacity === '1')
  await page.getByRole('button', { name: '停止投递', exact: true }).waitFor()
  await page.screenshot({ path: join(evidence, 'desktop.png'), fullPage: true })
  await page.getByRole('button', { name: '切换到深色' }).click()
  await page.setViewportSize({ width: 1024, height: 900 })
  await page.screenshot({ path: join(evidence, 'dark.png'), fullPage: true })
  streamEnabled = false
  for (const response of streams) response.end()
  await expectText(monitor.getByRole('status'), '定时同步')
  await expectText(liepin, '投递中')
  snapshotEnabled = false
  await expectText(monitor.getByRole('status'), '连接中断')
  assert.equal(await liepin.getByRole('button').isDisabled(), true)
  snapshotEnabled = true
  streamEnabled = true
  await expectText(monitor.getByRole('status'), '实时更新')
  await expectText(liepin, '投递中')
  assert.deepEqual(pageErrors, [])
  console.log('PASS: 独立启动/停止、停止等待、刷新恢复、错误可见、日志、断线轮询与重连恢复；Chrome 浅色/深色截图。')
  console.log(`证据目录: ${evidence}`)
} catch (error) {
  await page.screenshot({ path: join(evidence, 'failure.png'), fullPage: true })
  throw error
} finally {
  clearInterval(heartbeat)
  await browser.close()
  for (const response of streams) response.end()
  await Promise.all([new Promise(resolve => frontend.close(resolve)), new Promise(resolve => backend.close(resolve))])
}
