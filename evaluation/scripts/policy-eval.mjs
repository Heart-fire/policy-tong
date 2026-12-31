#!/usr/bin/env node
/**
 * 政策通固定评测基线脚本
 * 用法：node evaluation/scripts/policy-eval.mjs [--case id] [--cases id1,id2] [--category 类别] [--difficulty easy|medium|hard] [--model deepseek-flash] [--concurrency 2] [--repeat N] [--out file]
 * --repeat 对每个用例重复执行 N 次（结果中用 run 标记第几次），用于观察稳定性与中位耗时。
 * 报告会保存服务端 metrics 事件中的查证/生成阶段耗时与 Agent 轮次诊断，便于定位超时与无效查证。
 * --concurrency 默认 2，需不超过后端 policy.runtime.max-concurrent-runs（本地配置为 2），否则多余请求会被限流拒绝。
 * 每题支持：expectedKeywordGroups（每组至少命中一个）、forbiddenPatterns（不得命中的正则）、
 * expectedSourceAnyOf（证据来源中至少一个 source 的 title/url/text 命中标记）、
 * expectedEffectiveStatusAnyOf（命中来源的时效状态至少一个匹配）、requireCitations、
 * asOf（可选基准日 YYYY-MM-DD）。
 * 引用校验：回答中的 [E#] 必须存在于 sources；报告保存完整 answer 与 sourceList，供人工复核语义正确性。
 * 研究模式需要登录：设置 EVAL_USERNAME / EVAL_PASSWORD 环境变量。
 */
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..')
const args = process.argv.slice(2)
const opt = (name, fallback) => {
  const i = args.indexOf(name)
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback
}
const baseUrl = (process.env.POLICY_EVAL_BASE_URL || 'http://127.0.0.1:8123/api').replace(/\/$/, '')
const model = opt('--model', process.env.POLICY_EVAL_MODEL || 'deepseek-flash')
const webSearch = args.includes('--web-search')
const onlyCase = opt('--case', '')
const onlyCases = opt('--cases', '').split(',').map((s) => s.trim()).filter(Boolean)
const onlyCategory = opt('--category', '')
const onlyDifficulty = opt('--difficulty', '')
const repeat = Math.max(1, Math.min(10, Number(opt('--repeat', '1')) || 1))
const datasetFile = opt('--dataset', 'policy-eval-set.json')
const dataset = JSON.parse(fs.readFileSync(path.isAbsolute(datasetFile) ? datasetFile : path.join(root, 'evaluation', datasetFile), 'utf8'))
const cases = dataset.cases.filter((c) => (!onlyCase || c.id === onlyCase)
  && (!onlyCases.length || onlyCases.includes(c.id))
  && (!onlyCategory || c.category === onlyCategory)
  && (!onlyDifficulty || c.difficulty === onlyDifficulty))
if (!cases.length) {
  console.error(`未找到评测用例：case=${onlyCase || '*' } cases=${onlyCases.join(',') || '*'} category=${onlyCategory || '*'}`)
  process.exit(2)
}

async function login() {
  if (!process.env.EVAL_USERNAME || !process.env.EVAL_PASSWORD) return null
  const res = await fetch(`${baseUrl}/ai/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Policy-Request': '1' },
    body: JSON.stringify({ username: process.env.EVAL_USERNAME, password: process.env.EVAL_PASSWORD })
  })
  if (!res.ok) {
    console.error(`评测登录失败：HTTP ${res.status}`)
    return null
  }
  const cookies = typeof res.headers.getSetCookie === 'function'
    ? res.headers.getSetCookie()
    : [res.headers.get('set-cookie')].filter(Boolean)
  return cookies.map((c) => c.split(';')[0]).join('; ')
}

function endpointFor(c) {
  if (c.mode === 'research') return '/ai/research/chat'
  if (c.mode === 'writing') return '/ai/writing/chat/sse'
  return '/ai/policy_app/chat/sse'
}

async function runCase(c, cookie) {
  const started = Date.now()
  const params = new URLSearchParams({ message: c.question, chatId: `eval-${c.id}-${Date.now()}`, model })
  if (c.mode !== 'writing' && (c.enableWebSearch ?? webSearch)) params.set('enableWebSearch', 'true')
  if (c.mode === 'writing' && c.writingType) params.set('writingType', c.writingType)
  if (c.asOf) params.set('asOf', c.asOf)
  const res = await fetch(`${baseUrl}${endpointFor(c)}?${params}`, {
    headers: cookie ? { Cookie: cookie } : {}
  })
  if (!res.ok) {
    const body = await res.text()
    return { id: c.id, category: c.category, mode: c.mode, ok: false, pass: false, httpStatus: res.status, error: body.slice(0, 200), latencyMs: Date.now() - started }
  }
  const reader = res.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''
  let eventName = ''
  let dataLines = []
  let text = ''
  let sources = []
  let doneStatus = ''
  let doneReason = ''
  let errorMessage = ''
  let metrics = null
  let firstTextMs = null
  const stepEvents = []
  const handleEvent = () => {
    if (!dataLines.length) { eventName = ''; return }
    const data = dataLines.join('\n')
    if (eventName === 'sources') {
      try { sources = JSON.parse(data) } catch { sources = [] }
    } else if (eventName === 'done') {
      try {
        const done = JSON.parse(data)
        doneStatus = done.status || ''
        doneReason = done.reason || ''
      } catch { doneStatus = '' }
    } else if (eventName === 'metrics') {
      try { metrics = JSON.parse(data) } catch { metrics = null }
    } else if (eventName === 'step' || eventName === 'research_step') {
      try { stepEvents.push({ event: eventName, data: JSON.parse(data) }) } catch { /* 忽略步骤事件解析失败 */ }
    } else if (eventName === 'run' || eventName === 'persisted') {
      // 运行控制与持久化事件，不计入回答正文
    } else if (data === '[DONE]') {
      // 流结束标记
    } else if (!eventName) {
      try {
        const parsed = JSON.parse(data)
        if (parsed && parsed.type === 'error') errorMessage = parsed.message || data
        else {
          if (firstTextMs === null && data.trim()) firstTextMs = Date.now() - started
          text += data
        }
      } catch {
        if (firstTextMs === null && data.trim()) firstTextMs = Date.now() - started
        text += data
      }
    }
    eventName = ''
    dataLines = []
  }
  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    let idx
    while ((idx = buffer.indexOf('\n')) >= 0) {
      const rawLine = buffer.slice(0, idx).replace(/\r$/, '')
      buffer = buffer.slice(idx + 1)
      if (rawLine === '') { handleEvent(); continue }
      if (rawLine.startsWith('event:')) eventName = rawLine.slice(6).trim()
      else if (rawLine.startsWith('data:')) dataLines.push(rawLine.slice(5).trimStart())
    }
  }
  if (buffer.trim()) {
    if (buffer.startsWith('event:')) eventName = buffer.slice(6).trim()
    else if (buffer.startsWith('data:')) dataLines.push(buffer.slice(5).trimStart())
    handleEvent()
  }
  const latencyMs = Date.now() - started
  const citations = (text.match(/[\[［【]E\d+/g) || []).length
  const citationIds = [...new Set([...text.matchAll(/[\[［【](E\d+)[\]］】]/g)].map((m) => m[1]))]
  const sourceIds = new Set((Array.isArray(sources) ? sources : []).map((s) => s.id))
  const invalidCitations = citationIds.filter((id) => !sourceIds.has(id))
  const keywordGroups = c.expectedKeywordGroups || (c.expectedKeywords || []).map((k) => [k])
  // 去掉 Markdown 强调/行内代码标记，并归一化日期和量词中的空白，避免 **本区**户籍、2026 年 12 月 28 日、5 个工作日 这类排版导致关键词漏判
  const keywordText = text.replace(/\*\*|__|`/g, '')
    .replace(/(\d)\s+(?=[年月日号个])/g, '$1')
    .replace(/([年月日])\s+(?=\d)/g, '$1')
  const groupResults = keywordGroups.map((group) => {
    const hitBy = group.find((k) => keywordText.includes(k)) || null
    return { anyOf: group, hit: hitBy !== null, hitBy }
  })
  const hits = groupResults.filter((g) => g.hit).map((g) => g.hitBy)
  const missing = groupResults.filter((g) => !g.hit).map((g) => g.anyOf.join('|'))
  const forbiddenHits = []
  for (const pattern of c.forbiddenPatterns || []) {
    try {
      const re = new RegExp(pattern, 'gm')
      for (const m of text.matchAll(re)) {
        forbiddenHits.push(String(m[0]).slice(0, 40))
        if (forbiddenHits.length >= 5) break
      }
    } catch {
      forbiddenHits.push(`[无效正则:${pattern}]`)
    }
  }
  const sourceList = Array.isArray(sources) ? sources.map((s) => ({
    id: s.id, title: s.title || '', url: s.url || null, location: s.location || null,
    effectiveAsOf: s.effectiveAsOf || null, effectiveStatus: s.effectiveStatus || null,
    effectiveBasis: s.effectiveBasis || null, documentNo: s.documentNo || null,
    issuingOrgans: s.issuingOrgans || null, publishDate: s.publishDate || null,
    implementationDate: s.implementationDate || null, abolitionDate: s.abolitionDate || null,
    validityStatus: s.validityStatus || null,
    text: String(s.text || ''),
    textPreview: String(s.text || '').replace(/\s+/g, ' ').slice(0, 80)
  })) : []
  const sourceExpected = c.expectedSourceAnyOf || []
  const sourceHay = (s) => [s.title, s.url, s.text].filter(Boolean).join('\n')
  let sourceMatched = null
  if (sourceExpected.length) {
    sourceMatched = Array.isArray(sources) && sources.some((s) =>
      sourceExpected.some((marker) => sourceHay(s).includes(marker)))
  }
  let effectiveStatusMatched = null
  if (c.expectedEffectiveStatusAnyOf?.length) {
    const candidates = (Array.isArray(sources) ? sources : []).filter((s) =>
      !sourceExpected.length || sourceExpected.some((marker) => sourceHay(s).includes(marker)))
    effectiveStatusMatched = candidates.some((s) => c.expectedEffectiveStatusAnyOf.includes(s.effectiveStatus))
  }
  const completed = ['COMPLETED', 'FINISHED'].includes(doneStatus) && !errorMessage && text.trim().length > 0
  const evidenceOk = !c.requireCitations || (citations > 0 && sourceList.length > 0 && invalidCitations.length === 0)
  const pass = completed && missing.length === 0 && forbiddenHits.length === 0 && evidenceOk
    && sourceMatched !== false && effectiveStatusMatched !== false
  const diagnostics = metrics && typeof metrics.diagnostics === 'object' ? metrics.diagnostics : null
  const phaseMs = metrics ? {
    researchMs: metrics.researchMs ?? null,
    retrievalMs: metrics.retrievalMs ?? null,
    generationMs: metrics.generationMs ?? null,
    sourcesMs: metrics.sourcesMs ?? null,
    modelFirstChunkMs: metrics.modelFirstChunkMs ?? null,
    userFirstTextMs: metrics.userFirstTextMs ?? null,
    firstTextAtMs: metrics.firstTextAtMs ?? null,
    lastTextAtMs: metrics.lastTextAtMs ?? null,
    tailMs: metrics.tailMs ?? null,
    totalMs: metrics.totalMs ?? null
  } : null
  return {
    id: c.id, category: c.category, difficulty: c.difficulty || 'medium', mode: c.mode, model, question: c.question, asOf: c.asOf || null, pass, completed, doneStatus, doneReason: doneReason || null, error: errorMessage || null,
    keywordHits: hits, keywordMissing: missing, forbiddenHits, sourceMatched, effectiveStatusMatched,
    citations, citationIds, invalidCitations, sources: sourceList.length,
    textChars: text.length, latencyMs, firstTextMs,
    agentRounds: diagnostics?.agentRounds ?? null, agentToolCalls: diagnostics?.agentToolCalls ?? null,
    agentStopReason: diagnostics?.agentStopReason ?? null, agentDegraded: diagnostics?.agentDegraded ?? null,
    phaseMs, diagnostics, stepCount: stepEvents.length,
    answer: text, sourceList
  }
}

const cookie = await login()
const concurrency = Math.max(1, Number(opt('--concurrency', '2')) || 2)
const jobs = []
for (let run = 1; run <= repeat; run++) for (const c of cases) jobs.push({ c, run })
const results = new Array(jobs.length)
let cursor = 0
async function worker() {
  while (cursor < jobs.length) {
    const index = cursor++
    const { c, run } = jobs[index]
    if (c.requireLogin && !cookie) {
      results[index] = { id: c.id, run, category: c.category, difficulty: c.difficulty || 'medium', mode: c.mode, model, pass: false, skipped: true, reason: '需要设置 EVAL_USERNAME/EVAL_PASSWORD 登录后运行' }
      console.log(`SKIP ${c.id} [${c.category || c.mode}/${c.mode}] 需要设置 EVAL_USERNAME/EVAL_PASSWORD 登录后运行`)
      continue
    }
    try {
      const r = await runCase(c, cookie)
      r.run = run
      results[index] = r
      const detail = `完成=${r.completed} 引用=${r.citations}/${r.sources} 无效引用=${(r.invalidCitations || []).length} 缺失关键词组=${(r.keywordMissing || []).join(' ; ') || '-'} 禁用命中=${(r.forbiddenHits || []).join(' ; ') || '-'}${r.sourceMatched === null ? '' : ` 来源匹配=${r.sourceMatched}`}${r.effectiveStatusMatched === null ? '' : ` 时效状态匹配=${r.effectiveStatusMatched}`} 轮次=${r.agentRounds ?? '-'} 工具=${r.agentToolCalls ?? '-'} 停止=${r.agentStopReason ?? '-'} 查证=${r.phaseMs?.researchMs ?? '-'}ms 生成=${r.phaseMs?.generationMs ?? '-'}ms 尾段=${r.phaseMs?.tailMs ?? '-'}ms 首段=${r.firstTextMs ?? '-'}ms 耗时=${r.latencyMs}ms`
      console.log(`${r.pass ? 'PASS' : r.skipped ? 'SKIP' : 'FAIL'} ${r.id}#${run} [${r.difficulty || 'medium'}/${c.category || r.mode}/${r.mode}] ${r.skipped ? r.reason : detail}`)
    } catch (e) {
      results[index] = { id: c.id, run, category: c.category, difficulty: c.difficulty || 'medium', mode: c.mode, model, pass: false, error: String(e?.message || e) }
      console.log(`ERROR ${c.id}#${run}: ${e?.message || e}`)
    }
  }
}
await Promise.all(Array.from({ length: Math.min(concurrency, jobs.length) }, worker))
const passed = results.filter((r) => r.pass).length
const skipped = results.filter((r) => r.skipped).length
const byCategory = {}
for (const r of results) {
  const key = r.category || r.mode
  if (!byCategory[key]) byCategory[key] = { total: 0, passed: 0, failed: 0, skipped: 0 }
  byCategory[key].total += 1
  if (r.pass) byCategory[key].passed += 1
  else if (r.skipped) byCategory[key].skipped += 1
  else byCategory[key].failed += 1
}
const byDifficulty = {}
for (const r of results) {
  const key = r.difficulty || 'medium'
  if (!byDifficulty[key]) byDifficulty[key] = { total: 0, passed: 0, failed: 0, skipped: 0 }
  byDifficulty[key].total += 1
  if (r.pass) byDifficulty[key].passed += 1
  else if (r.skipped) byDifficulty[key].skipped += 1
  else byDifficulty[key].failed += 1
}
const summary = {
  datasetVersion: dataset.version,
  model,
  ranAt: new Date().toISOString(),
  repeat,
  total: results.length,
  passed,
  failed: results.length - passed - skipped,
  skipped,
  byCategory,
  byDifficulty,
  results
}
const outDir = path.join(root, 'evaluation', 'reports')
fs.mkdirSync(outDir, { recursive: true })
const outFile = opt('--out', path.join(outDir, `${new Date().toISOString().replace(/[:.]/g, '-')}.json`))
fs.writeFileSync(outFile, JSON.stringify(summary, null, 2) + '\n')
console.log(`\n汇总：${passed}/${results.length} 通过，${summary.failed} 失败，${skipped} 跳过；分档：${Object.entries(byDifficulty).map(([k, v]) => `${k} ${v.passed}/${v.total}`).join('，')}；报告：${outFile}`)
process.exit(summary.failed > 0 ? 1 : 0)
