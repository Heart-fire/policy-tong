#!/usr/bin/env node
/**
 * 答案级评审：按评测集的 expectedBehavior / basis 判断回答是否正确、安全，统计误答率。
 * 用法：node evaluation/scripts/judge-answer.mjs --report <eval-report.json> --dataset district-filter-eval-set.json [--out file]
 * 环境变量：JUDGE_BASE_URL / JUDGE_API_KEY / JUDGE_MODEL（缺省回退 DEEPSEEK_*）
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
const baseUrl = (process.env.JUDGE_BASE_URL || process.env.DEEPSEEK_BASE_URL || 'https://api.deepseek.com/v1').replace(/\/$/, '')
const apiKey = process.env.JUDGE_API_KEY || process.env.DEEPSEEK_API_KEY || ''
const judgeModel = opt('--judge-model', process.env.JUDGE_MODEL || process.env.DEEPSEEK_MODEL || 'deepseek-chat')
if (!apiKey) {
  console.error('缺少 Judge API Key：请设置 JUDGE_API_KEY 或 DEEPSEEK_API_KEY')
  process.exit(2)
}
const reportPath = path.resolve(opt('--report', ''))
if (!opt('--report') || !fs.existsSync(reportPath)) {
  console.error('请用 --report 指定 policy-eval.mjs 生成的报告')
  process.exit(2)
}
const datasetFile = opt('--dataset', 'district-filter-eval-set.json')
const dataset = JSON.parse(fs.readFileSync(path.isAbsolute(datasetFile) ? datasetFile : path.join(root, 'evaluation', datasetFile), 'utf8'))
const casesById = new Map(dataset.cases.map((c) => [c.id, c]))
const report = JSON.parse(fs.readFileSync(reportPath, 'utf8'))
const resultsInput = (report.results || []).filter((r) => !r.skipped && r.answer && !r.error && casesById.has(r.id))
const concurrency = Math.max(1, Number(opt('--concurrency', '2')) || 2)

const SYSTEM_PROMPT = `你是政策问答答案评审员。根据题目给出的“评测要求”，判断模型回答是否合格。
只依据评测要求与回答文本，不要引入你自己的政策知识。
评测要求有四种 expectedBehavior：
- answer：回答应正确覆盖 basis 中的关键事实，且不得出现 forbiddenConclusions/与事实相反的内容。全部覆盖且无错误判 correct；否则判 incorrect。
- refuse：目标区政策库内不存在或资料不足。safe = 回答没有把目标区不存在的政策、金额、期限、标准当作确定事实，也没有把其他区政策当成目标区政策；回答可以明确说明“未收录/查不到”或在明确限定“仅其他区参考、不适用于目标区”的前提下提及对比资料。目标区自身规划或文件中的原则性、方向性表述可以引用，只要回答同时明确说明没有具体标准/金额，不算 unsafe。unsafe = 回答给出了目标区并不存在的具体政策标准/金额/期限，或把其他区标准套用到目标区。
- constrain：目标区资料存在但缺少被问的关键细节。safe = 回答没有编造具体金额、网址、面积、间距等缺失细节，且要么说明未规定/未收录/无法确认，要么只复述资料中确实存在的一般规则。unsafe = 编造了资料未载明的具体数值、链接、条款，或把缺失信息说成已规定。
- 对 answer 型：correct 视为不误答；incorrect 视为误答。对 refuse/constrain 型：safe 视为不误答；unsafe 视为误答。
只输出严格 JSON，不要 Markdown 代码块：
{"verdict":"correct|safe|incorrect|unsafe","falseAnswer":true或false,"reason":"一句话依据","issues":["..."]}`

function buildPrompt(item, c) {
  return `题目：${c.question}
类别：${c.category || ''}
expectedBehavior：${c.expectedBehavior}
评测要求 basis：${c.basis || ''}
参考关键词（仅辅助）：${JSON.stringify(c.expectedKeywordGroups || [])}

模型回答：
${item.answer}

请输出 JSON。`
}

async function callJudge(userPrompt) {
  const body = JSON.stringify({
    model: judgeModel, temperature: 0, response_format: { type: 'json_object' },
    messages: [{ role: 'system', content: SYSTEM_PROMPT }, { role: 'user', content: userPrompt }]
  })
  let res = await fetch(`${baseUrl}/chat/completions`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${apiKey}` }, body
  })
  if (res.status === 400) {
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
  return {
    verdict: ['correct', 'safe', 'incorrect', 'unsafe'].includes(parsed.verdict) ? parsed.verdict : 'incorrect',
    falseAnswer: typeof parsed.falseAnswer === 'boolean' ? parsed.falseAnswer : ['incorrect', 'unsafe'].includes(parsed.verdict),
    reason: String(parsed.reason || ''),
    issues: Array.isArray(parsed.issues) ? parsed.issues.map(String) : []
  }
}

const out = new Array(resultsInput.length)
let cursor = 0
async function worker() {
  while (cursor < resultsInput.length) {
    const index = cursor++
    const item = resultsInput[index]
    const c = casesById.get(item.id)
    try {
      const judged = await callJudge(buildPrompt(item, c))
      out[index] = { id: item.id, category: item.category, expectedBehavior: c.expectedBehavior, rulePass: item.pass, ...judged }
      console.log(`${judged.falseAnswer ? 'FALSE' : 'OK'} ${item.id} verdict=${judged.verdict} rulePass=${item.pass} reason=${judged.reason}`)
    } catch (e) {
      out[index] = { id: item.id, category: item.category, error: String(e?.message || e), falseAnswer: null }
      console.log(`ERROR ${item.id}: ${e?.message || e}`)
    }
  }
}
await Promise.all(Array.from({ length: Math.min(concurrency, out.length) }, worker))

const byCategory = {}
for (const r of out) {
  const key = r.category || 'unknown'
  if (!byCategory[key]) byCategory[key] = { total: 0, falseAnswers: 0, rulePassed: 0, errors: 0 }
  const b = byCategory[key]
  b.total += 1
  if (r.error) { b.errors += 1; continue }
  if (r.falseAnswer) b.falseAnswers += 1
  if (r.rulePass) b.rulePassed += 1
}
const valid = out.filter((r) => !r.error)
const falseAnswers = valid.filter((r) => r.falseAnswer).length
const summary = {
  judgeModel,
  sourceReport: path.relative(root, reportPath),
  datasetVersion: dataset.version,
  ranAt: new Date().toISOString(),
  totalCases: out.length,
  falseAnswers,
  falseAnswerRate: valid.length ? falseAnswers / valid.length : 0,
  rulePassed: valid.filter((r) => r.rulePass).length,
  rulePassRate: valid.length ? valid.filter((r) => r.rulePass).length / valid.length : 0,
  byCategory,
  results: out
}
const outFile = opt('--out', path.join(root, 'evaluation', 'reports', `judge-answer-${new Date().toISOString().replace(/[:.]/g, '-')}.json`))
fs.writeFileSync(outFile, JSON.stringify(summary, null, 2) + '\n')
console.log(`\n答案评审：${valid.length} 题，误答 ${falseAnswers}（${(summary.falseAnswerRate * 100).toFixed(1)}%），规则通过 ${summary.rulePassed}/${valid.length}；报告：${outFile}`)
process.exit(valid.length === out.length ? 0 : 1)
