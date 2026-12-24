#!/usr/bin/env node
/**
 * 容量压测脚本（需后端以 loadtest profile 启动）。
 * 用法：
 *   node evaluation/scripts/loadtest.mjs --levels 1,2,4,8 --work-ms 2000 --chunks 10 --waves 2
 *   --base-url http://127.0.0.1:8123/api
 * 每个 level 并发发起一轮（wave）SSE 请求，不重试；统计完成/拒绝/失败和延迟分位。
 */
import fs from 'node:fs'
import path from 'node:path'

const args = process.argv.slice(2)
const opt = (name, fallback) => {
  const i = args.indexOf(name)
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback
}
const baseUrl = opt('--base-url', process.env.POLICY_LOADTEST_BASE_URL || 'http://127.0.0.1:8123/api').replace(/\/$/, '')
const levels = opt('--levels', '1,2,4,8').split(',').map((s) => Number(s.trim())).filter((n) => Number.isInteger(n) && n > 0)
const workMs = Math.max(0, Number(opt('--work-ms', '2000')) || 0)
const chunks = Math.max(1, Number(opt('--chunks', '10')) || 10)
const waves = Math.max(1, Number(opt('--waves', '2')) || 1)
const timeoutMs = Math.max(5000, Number(opt('--timeout-ms', String(workMs + 30000))) || workMs + 30000)
const sameConversationCount = Math.max(0, Number(opt('--same-conversation-count', '2')) || 0)
const runId = `lt-${Date.now()}`
const outFile = opt('--out', path.join('evaluation', 'reports', `loadtest-${new Date().toISOString().replace(/[:.]/g, '-')}.json`))

function percentile(sorted, p) {
  if (!sorted.length) return null
  const index = Math.min(sorted.length - 1, Math.max(0, Math.ceil(p * sorted.length) - 1))
  return sorted[index]
}

function stats(values) {
  if (!values.length) return { count: 0, min: null, p50: null, p95: null, p99: null, max: null, avg: null }
  const sorted = [...values].sort((a, b) => a - b)
  const avg = Math.round(values.reduce((a, b) => a + b, 0) / values.length)
  return {
    count: sorted.length,
    min: Math.round(sorted[0]),
    p50: Math.round(percentile(sorted, 0.5)),
    p95: Math.round(percentile(sorted, 0.95)),
    p99: Math.round(percentile(sorted, 0.99)),
    max: Math.round(sorted[sorted.length - 1]),
    avg
  }
}

function summarize(results, waveElapsedMs) {
  const completed = results.filter((r) => r.outcome === 'COMPLETED')
  const rejected = results.filter((r) => r.outcome === 'REJECTED')
  const failed = results.filter((r) => !['COMPLETED', 'REJECTED'].includes(r.outcome))
  const rejectedByCode = {}
  for (const r of rejected) rejectedByCode[r.rejectCode || 'UNKNOWN'] = (rejectedByCode[r.rejectCode || 'UNKNOWN'] || 0) + 1
  const wallMs = waveElapsedMs
  return {
    requested: results.length,
    completed: completed.length,
    rejected: rejected.length,
    rejectedByCode,
    failed: failed.length,
    failedSamples: failed.slice(0, 3),
    latencyMs: stats(results.map((r) => r.latencyMs)),
    completedLatencyMs: stats(completed.map((r) => r.latencyMs)),
    rejectedLatencyMs: stats(rejected.map((r) => r.latencyMs)),
    completedPerMinute: wallMs > 0 ? Math.round((completed.length * 60000 / wallMs) * 100) / 100 : 0
  }
}

async function runOne(conversationId) {
  const started = performance.now()
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeoutMs)
  let outcome = null
  let rejectCode = null
  let doneStatus = null
  let chunksReceived = 0
  let httpStatus = 0
  let error = null
  try {
    const url = `${baseUrl}/ai/loadtest/sse?conversationId=${encodeURIComponent(conversationId)}&workMs=${workMs}&chunks=${chunks}`
    const res = await fetch(url, { signal: controller.signal, headers: { Accept: 'text/event-stream' } })
    httpStatus = res.status
    if (!res.ok || !res.body) throw new Error(`HTTP ${res.status}`)
    const reader = res.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    let eventName = 'message'
    let dataLines = []
    const dispatch = () => {
      if (!dataLines.length) { eventName = 'message'; return }
      const data = dataLines.join('\n')
      const name = eventName
      eventName = 'message'
      dataLines = []
      if (data === '[DONE]') return
      if (name === 'done') {
        try {
          const parsed = JSON.parse(data)
          doneStatus = parsed.status || null
          outcome = doneStatus
        } catch {
          outcome = 'INVALID_DONE'
        }
        return
      }
      if (name === 'run') return
      try {
        const parsed = JSON.parse(data)
        if (parsed && parsed.type === 'error') {
          rejectCode = parsed.code || 'UNKNOWN'
          outcome = 'REJECTED'
          return
        }
      } catch {
        // 普通文本 chunk
      }
      chunksReceived++
    }
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      let index
      while ((index = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, index).replace(/\r$/, '')
        buffer = buffer.slice(index + 1)
        if (line === '') dispatch()
        else if (line.startsWith('event:')) eventName = line.slice(6).trim()
        else if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart())
      }
    }
    dispatch()
  } catch (e) {
    error = e.name === 'AbortError' ? 'TIMEOUT' : String(e.message || e)
  } finally {
    clearTimeout(timer)
  }
  const latencyMs = Math.round(performance.now() - started)
  if (!outcome) outcome = error ? 'FAILED' : 'NO_DONE'
  if (outcome !== 'COMPLETED' && error && outcome !== 'REJECTED') outcome = error === 'TIMEOUT' ? 'TIMEOUT' : 'FAILED'
  return { conversationId, outcome, rejectCode, doneStatus, chunksReceived, httpStatus, latencyMs, error }
}

async function runLevel(level) {
  const results = []
  const waveSummaries = []
  for (let wave = 0; wave < waves; wave++) {
    const waveStarted = performance.now()
    const batch = Array.from({ length: level }, (_, i) =>
      runOne(`${runId}-c${level}-w${wave}-${i}`))
    const waveResults = await Promise.all(batch)
    const waveElapsed = Math.round(performance.now() - waveStarted)
    results.push(...waveResults)
    waveSummaries.push({ wave: wave + 1, wallMs: waveElapsed, ...summarize(waveResults, waveElapsed) })
  }
  const totalWallMs = waveSummaries.reduce((sum, w) => sum + w.wallMs, 0)
  return { level, workMs, chunks, waves, wallMs: totalWallMs, ...summarize(results, totalWallMs), waveSummaries }
}

async function runSameConversation() {
  if (sameConversationCount < 2) return null
  const conversationId = `${runId}-same`
  const started = performance.now()
  const results = await Promise.all(Array.from({ length: sameConversationCount }, () => runOne(conversationId)))
  const wallMs = Math.round(performance.now() - started)
  return { conversationId, concurrency: sameConversationCount, wallMs, ...summarize(results, wallMs), samples: results }
}

const report = {
  baseUrl,
  startedAt: new Date().toISOString(),
  workMs,
  chunks,
  waves,
  timeoutMs,
  levels: [],
  sameConversation: null
}

console.log(`loadtest base=${baseUrl} workMs=${workMs} chunks=${chunks} waves=${waves} timeoutMs=${timeoutMs}`)
console.log('level | req | done | rejected(byCode) | failed | p50 | p95 | p99 | done/min')
for (const level of levels) {
  const row = await runLevel(level)
  report.levels.push(row)
  console.log(
    `${String(row.level).padStart(5)} | ${String(row.requested).padStart(3)} | ${String(row.completed).padStart(4)} | ` +
    `${JSON.stringify(row.rejectedByCode).padEnd(40)} | ${String(row.failed).padStart(6)} | ` +
    `${String(row.completedLatencyMs.p50 ?? '-').padStart(4)} | ${String(row.completedLatencyMs.p95 ?? '-').padStart(4)} | ` +
    `${String(row.completedLatencyMs.p99 ?? '-').padStart(4)} | ${row.completedPerMinute}`
  )
}

if (sameConversationCount >= 2) {
  const same = await runSameConversation()
  report.sameConversation = same
  console.log(`same-conversation x${sameConversationCount}: ${JSON.stringify({ completed: same.completed, rejectedByCode: same.rejectedByCode, failed: same.failed, p95: same.latencyMs.p95 })}`)
}

report.finishedAt = new Date().toISOString()
fs.mkdirSync(path.dirname(outFile), { recursive: true })
fs.writeFileSync(outFile, `${JSON.stringify(report, null, 2)}\n`)
console.log(`report: ${outFile}`)
