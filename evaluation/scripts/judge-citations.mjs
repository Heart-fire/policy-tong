#!/usr/bin/env node
/**
 * 引用支持度评审（LLM-as-judge，Rubric v1 见 evaluation/judge-rubric.md）
 * 用法：node evaluation/scripts/judge-citations.mjs [--report evaluation/reports/xxx.json] [--case id] [--out file]
 * 环境变量：JUDGE_BASE_URL / JUDGE_API_KEY / JUDGE_MODEL（缺省回退 DEEPSEEK_BASE_URL / DEEPSEEK_API_KEY / DEEPSEEK_MODEL）
 * 需要先有 policy-eval.mjs 生成的报告（含 answer 与 sourceList[].text）。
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
const RUBRIC_VERSION = 'v1'
const VERDICTS = new Set(['supported', 'partially_supported', 'unsupported', 'contradicted', 'uncited'])
const baseUrl = (process.env.JUDGE_BASE_URL || process.env.DEEPSEEK_BASE_URL || 'https://api.deepseek.com/v1').replace(/\/$/, '')
const apiKey = process.env.JUDGE_API_KEY || process.env.DEEPSEEK_API_KEY || ''
const judgeModel = opt('--judge-model', process.env.JUDGE_MODEL || process.env.DEEPSEEK_MODEL || 'deepseek-chat')
if (!apiKey) {
  console.error('缺少 Judge API Key：请设置 JUDGE_API_KEY 或 DEEPSEEK_API_KEY')
  process.exit(2)
}

function latestReport() {
  const dir = path.join(root, 'evaluation', 'reports')
  const files = fs.readdirSync(dir)
    .filter((f) => f.endsWith('.json') && !f.startsWith('judge-'))
    .map((f) => ({ f, t: fs.statSync(path.join(dir, f)).mtimeMs }))
    .sort((a, b) => b.t - a.t)
  if (!files.length) throw new Error('evaluation/reports 下没有评测报告，请先运行 evaluation/scripts/policy-eval.mjs')
  return path.join(dir, files[0].f)
}

const reportPath = path.resolve(opt('--report', latestReport()))
const onlyCase = opt('--case', '')
const limit = Number(opt('--limit', '0'))
const concurrency = Math.max(1, Number(opt('--concurrency', '2')) || 2)
const report = JSON.parse(fs.readFileSync(reportPath, 'utf8'))
// 写作模式不检索证据，不参与引用支持度评审
let cases = (report.results || []).filter((r) => !r.skipped && r.mode !== 'writing' && r.answer && !r.error && (!onlyCase || r.id === onlyCase))
if (limit > 0) cases = cases.slice(0, limit)
if (!cases.length) {
  console.error('没有可评审的用例（需要带 answer 的评测报告）')
  process.exit(2)
}

const SYSTEM_PROMPT = `你是政策问答引用核验员，按「引用支持度评审 Rubric ${RUBRIC_VERSION}」工作。
只判断回答中的结论是否被所给证据支持，不要用你自己的法律知识判断对错，也不要求证据之外的外部知识。
把回答拆成带业务/法律含义的原子结论；纯建议、过渡语、格式排版不计。每条结论给出直接引用的 [E#] 编号（没有则 []）和判定：
- supported：被所引证据明确支持（归纳、同义改写、日期/数字/主体正确都算）
- partially_supported：部分支持，或表述比证据更强/更泛
- unsupported：所引证据没提到且无反证，或引用了不存在的编号
- contradicted：所引证据与结论相反
- uncited：含具体政策事实/规则但没有引用任何证据
特殊规则：
1) 资料缺失/拒答（如库内未收录、查不到、无法确认、不能仅凭发布日期判断）若证据确实没有该信息且未编造，判 supported。
2) 证据元数据里的时效标注（已施行/尚未施行/已废止/未收录明确时效信息）是有效依据；把尚未施行说成已生效、把未收录说成确定有效，判 contradicted 或 unsupported。
3) 正确说明跨区资料不适用且有引用，判 supported。
4) 只输出严格 JSON，不要 Markdown 代码块，格式：{"claims":[{"claim":"...","citations":["E1"],"verdict":"supported","reason":"..."}]}`

function buildUserPrompt(item) {
  const sourceMap = new Map((item.sourceList || []).map((s) => [s.id, s]))
  const citedIds = [...new Set([...String(item.answer).matchAll(/[\[［](E\d+)[\]］]/g)].map((m) => m[1]))]
  // 不再截断 citedIds 为前 12 条：长回答引用编号较多时，缺失证据会被误判为 unsupported。
  const evidence = citedIds.map((id) => sourceMap.get(id)).filter(Boolean)
  const blocks = evidence.map((s) => {
    const text = String(s.text || s.textPreview || '').replace(/\s+/g, ' ').slice(0, 1500)
    const meta = [
      s.title, s.sourceUrl || s.url,
      s.documentNo ? `文号:${s.documentNo}` : null,
      s.issuingOrgans ? `发文机关:${s.issuingOrgans}` : null,
      s.publishDate ? `发布日期:${s.publishDate}` : null,
      s.implementationDate ? `实施日期:${s.implementationDate}` : null,
      s.abolitionDate ? `废止日期:${s.abolitionDate}` : null,
      s.validityStatus ? `来源有效性:${s.validityStatus}` : null,
      s.effectiveAsOf ? `时效截至${s.effectiveAsOf}:${s.effectiveStatus}(${s.effectiveBasis || ''})` : null
    ].filter(Boolean).join(' | ')
    return `[${s.id}] ${meta}\n${text}`
  }).join('\n\n')
  return `问题：${item.question || '(见评测题集)'}\n基准日 asOf：${item.asOf || '默认当天'}\n\n回答：\n${item.answer}\n\n回答引用的证据：\n${blocks || '(回答未引用任何证据)'}\n\n请输出 JSON。`
}

async function callJudge(userPrompt) {
  const body = JSON.stringify({
    model: judgeModel,
    temperature: 0,
    response_format: { type: 'json_object' },
    messages: [{ role: 'system', content: SYSTEM_PROMPT }, { role: 'user', content: userPrompt }]
  })
  let res = await fetch(`${baseUrl}/chat/completions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${apiKey}` },
    body
  })
  if (res.status === 400) {
    // 部分兼容端点不支持 response_format，去掉后重试一次
    const bodyNoFormat = JSON.stringify({
      model: judgeModel, temperature: 0,
      messages: [{ role: 'system', content: SYSTEM_PROMPT }, { role: 'user', content: userPrompt }]
    })
    res = await fetch(`${baseUrl}/chat/completions`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${apiKey}` }, body: bodyNoFormat
    })
  }
  if (!res.ok) throw new Error(`judge HTTP ${res.status}: ${(await res.text()).slice(0, 300)}`)
  const data = await res.json()
  const content = data?.choices?.[0]?.message?.content
  if (!content) throw new Error('judge 返回为空')
  const cleaned = String(content).trim().replace(/^```(?:json)?\s*/i, '').replace(/```\s*$/, '')
  let parsed
  try { parsed = JSON.parse(cleaned) }
  catch {
    const start = cleaned.indexOf('{'); const end = cleaned.lastIndexOf('}')
    if (start < 0 || end <= start) throw new Error(`judge 输出不是 JSON：${cleaned.slice(0, 160)}`)
    parsed = JSON.parse(cleaned.slice(start, end + 1))
  }
  const claims = Array.isArray(parsed.claims) ? parsed.claims : []
  return claims.map((c) => ({
    claim: String(c.claim || ''),
    citations: Array.isArray(c.citations) ? c.citations.map(String) : [],
    verdict: VERDICTS.has(c.verdict) ? c.verdict : 'unsupported',
    reason: String(c.reason || '')
  }))
}

const judgeDatasetFile = opt('--dataset', 'policy-eval-set.json')
const casesById = new Map(JSON.parse(fs.readFileSync(path.isAbsolute(judgeDatasetFile) ? judgeDatasetFile : path.join(root, 'evaluation', judgeDatasetFile), 'utf8')).cases.map((c) => [c.id, c]))

async function judgeOne(item) {
  const datasetCase = casesById.get(item.id) || {}
  const enriched = { ...item, question: datasetCase.question, asOf: item.asOf || datasetCase.asOf || null }
  const claims = await callJudge(buildUserPrompt(enriched))
  const counts = { supported: 0, partially_supported: 0, unsupported: 0, contradicted: 0, uncited: 0 }
  for (const c of claims) counts[c.verdict] += 1
  const total = claims.length
  return {
    id: item.id,
    category: item.category,
    asOf: enriched.asOf,
    rulePass: item.pass,
    totalClaims: total,
    counts,
    supportedRate: total ? counts.supported / total : 0,
    groundedRate: total ? (counts.supported + counts.partially_supported) / total : 0,
    claims
  }
}

const results = new Array(cases.length)
let cursor = 0
async function worker() {
  while (cursor < cases.length) {
    const index = cursor++
    const item = cases[index]
    try {
      results[index] = await judgeOne(item)
      const r = results[index]
      console.log(`${r.totalClaims ? 'OK' : 'EMPTY'} ${item.id} claims=${r.totalClaims} supported=${r.counts.supported} partial=${r.counts.partially_supported} unsupported=${r.counts.unsupported} contradicted=${r.counts.contradicted} uncited=${r.counts.uncited}`)
    } catch (e) {
      results[index] = { id: item.id, category: item.category, error: String(e?.message || e), totalClaims: 0, counts: { supported: 0, partially_supported: 0, unsupported: 0, contradicted: 0, uncited: 0 } }
      console.log(`ERROR ${item.id}: ${e?.message || e}`)
    }
  }
}
await Promise.all(Array.from({ length: Math.min(concurrency, cases.length) }, worker))

const totals = { supported: 0, partially_supported: 0, unsupported: 0, contradicted: 0, uncited: 0 }
let totalClaims = 0
let failedCases = 0
for (const r of results) {
  if (r.error) { failedCases += 1; continue }
  totalClaims += r.totalClaims
  for (const k of Object.keys(totals)) totals[k] += r.counts[k]
}
const summary = {
  rubricVersion: RUBRIC_VERSION,
  judgeModel,
  sourceReport: path.relative(root, reportPath),
  ranAt: new Date().toISOString(),
  totalCases: results.length,
  failedCases,
  totalClaims,
  totals,
  metrics: {
    supportedRate: totalClaims ? totals.supported / totalClaims : 0,
    groundedRate: totalClaims ? (totals.supported + totals.partially_supported) / totalClaims : 0,
    unsupportedRate: totalClaims ? (totals.unsupported + totals.contradicted) / totalClaims : 0,
    uncitedRate: totalClaims ? totals.uncited / totalClaims : 0
  },
  results
}
const outDir = path.join(root, 'evaluation', 'reports')
const outFile = opt('--out', path.join(outDir, `judge-${new Date().toISOString().replace(/[:.]/g, '-')}.json`))
fs.writeFileSync(outFile, JSON.stringify(summary, null, 2) + '\n')
console.log(`\n引用评审（Rubric ${RUBRIC_VERSION}，judge=${judgeModel}）：${results.length} 题 / ${totalClaims} 条结论；supported=${totals.supported} partially=${totals.partially_supported} unsupported=${totals.unsupported} contradicted=${totals.contradicted} uncited=${totals.uncited}；失败题=${failedCases}`)
console.log(`supportedRate=${(summary.metrics.supportedRate * 100).toFixed(1)}% groundedRate=${(summary.metrics.groundedRate * 100).toFixed(1)}% unsupportedRate=${(summary.metrics.unsupportedRate * 100).toFixed(1)}% uncitedRate=${(summary.metrics.uncitedRate * 100).toFixed(1)}%`)
console.log(`报告：${outFile}`)
process.exit(failedCases > 0 ? 1 : 0)
