<template>
  <section v-if="pathSteps.length || rounds.length" class="research-progress" :aria-label="isQuickAnswer ? '回答过程' : '深度思考过程'">
    <button
      type="button"
      class="research-overview"
      :class="{ 'is-running': Boolean(runningStep) }"
      :aria-expanded="open"
      aria-controls="research-timeline-body"
      @click="toggleProcess"
    >
      <span v-if="runningStep" class="overview-dot" aria-hidden="true"></span>
      <svg v-else class="overview-icon" :class="{ failed, stopped }" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <template v-if="stopped"><path d="M6 6h12v12H6z" /></template>
        <template v-else><path d="M20 6 9 17l-5-5" /></template>
      </svg>
      <span class="overview-title">{{ headerTitle }}</span>
      <span v-if="headerMeta" class="overview-meta">{{ headerMeta }}</span>
      <svg class="overview-chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <path d="m9 6 6 6-6 6" />
      </svg>
    </button>

    <div v-show="open" id="research-timeline-body" class="research-body">
    <ol v-if="pathSteps.length" class="timeline-list">
      <li
        v-for="step in pathSteps"
        :key="step.id"
        class="timeline-step"
        :class="[`step-${(step.status || 'completed').toLowerCase()}`]"
      >
        <button
          type="button"
          class="step-toggle"
          :aria-expanded="isOpen(step)"
          :aria-controls="`step-body-${step.id}`"
          @click="toggle(step)"
        >
          <span class="step-icon" aria-hidden="true">
            <span v-if="step.status === 'RUNNING'" class="spinner"></span>
            <svg v-else viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
              <path v-for="(d, index) in iconPaths(step)" :key="index" :d="d" />
            </svg>
          </span>
          <span class="step-title">{{ stepTitle(step) }}</span>
          <span v-if="stepSummary(step) && !isOpen(step)" class="step-summary">{{ stepSummary(step) }}</span>
          <span v-if="step.durationMs > 0" class="step-duration">{{ formatDuration(step.durationMs) }}</span>
          <svg class="step-chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="m9 6 6 6-6 6" />
          </svg>
        </button>

        <div v-show="isOpen(step)" :id="`step-body-${step.id}`" class="step-body">
          <!-- 联网搜索：编号链接 + 站点 + 发布日期 -->
          <template v-if="step.details && step.details.kind === 'web_search'">
            <div class="detail-meta">
              搜索词：<strong>{{ step.details.query }}</strong>
              <span v-if="step.details.count"> · 共 {{ step.details.count }} 条结果（按发布日期倒序）</span>
            </div>
            <ol v-if="detailItems(step).length" class="result-list">
              <li v-for="(item, index) in detailItems(step)" :key="item.url || index" class="result-item">
                <span class="result-index">{{ item.index || index + 1 }}.</span>
                <div class="result-main">
                  <a
                    v-if="safeUrl(item.url)"
                    class="result-link"
                    :href="safeUrl(item.url)"
                    target="_blank"
                    rel="noopener noreferrer"
                    :title="item.url"
                  >{{ item.title || '（无标题）' }}<span class="ext" aria-hidden="true">↗</span></a>
                  <span v-else class="result-link is-text">{{ item.title || '（无标题）' }}</span>
                  <div class="result-sub">
                    <span v-if="item.site">{{ item.site }}</span>
                    <span v-if="item.publishedAt">发布日期 {{ formatDate(item.publishedAt) }}</span>
                  </div>
                  <p v-if="item.summary" class="result-snippet">{{ item.summary }}</p>
                </div>
              </li>
            </ol>
            <p v-else class="detail-empty">未搜索到结果。</p>
          </template>

          <!-- 知识库检索 / 读取原文 -->
          <template v-else-if="step.details && (step.details.kind === 'search_knowledge' || step.details.kind === 'read_document')">
            <div class="detail-meta">
              <template v-if="step.details.query">检索词：<strong>{{ step.details.query }}</strong> · </template>
              <template v-if="step.details.kind === 'search_knowledge'">命中 {{ step.details.count || 0 }} 条政策片段</template>
              <template v-else>读取 {{ step.details.count || 0 }} 条原文片段</template>
            </div>
            <ul v-if="detailItems(step).length" class="result-list">
              <li v-for="(item, index) in detailItems(step)" :key="item.chunkId || index" class="result-item">
                <span class="result-index">{{ index + 1 }}.</span>
                <div class="result-main">
                  <div class="result-title-text">{{ item.title || '未命名资料' }}</div>
                  <div class="result-sub">
                    <span v-if="item.location">{{ item.location }}</span>
                    <span v-if="item.region">{{ item.region }}</span>
                    <span v-if="item.documentNo">{{ item.documentNo }}</span>
                    <span v-if="item.issuingOrgans">{{ item.issuingOrgans }}</span>
                  </div>
                  <p v-if="item.snippet" class="result-snippet">{{ item.snippet }}</p>
                </div>
              </li>
            </ul>
            <p v-else class="detail-empty">未检索到匹配的政策片段。</p>
          </template>

          <!-- 网页抓取 -->
          <template v-else-if="step.details && step.details.kind === 'web_fetch'">
            <div class="detail-meta">抓取网页 · {{ step.details.charCount || 0 }} 字{{ step.details.truncated ? '（正文已截断）' : '' }}</div>
            <a
              v-if="safeUrl(step.details.url)"
              class="result-link"
              :href="safeUrl(step.details.url)"
              target="_blank"
              rel="noopener noreferrer"
            >{{ step.details.title || step.details.url }}<span class="ext" aria-hidden="true">↗</span></a>
            <div class="result-sub">{{ step.details.url }}</div>
            <p v-if="step.details.preview" class="result-snippet fetch-preview">{{ step.details.preview }}</p>
          </template>

          <!-- 需求梳理 -->
          <template v-else-if="step.name === 'query-rewrite'">
            <div class="detail-label">原问题</div>
            <p class="detail-text">{{ step.inputSummary }}</p>
            <div class="detail-label">梳理结果</div>
            <p class="detail-text">{{ step.outputSummary || '已完成需求梳理' }}</p>
          </template>

          <!-- 模型查证思路 -->
          <template v-else-if="step.name === 'agent-thought'">
            <p class="detail-thought">{{ step.outputSummary || '正在思考…' }}</p>
          </template>

          <!-- 失败 -->
          <template v-else-if="step.status === 'FAILED'">
            <p class="detail-error">{{ step.outputSummary || '执行失败' }}</p>
          </template>

          <!-- 其它技能/工具或旧数据降级 -->
          <template v-else>
            <p v-if="cleanInput(step)" class="detail-text">输入：{{ cleanInput(step) }}</p>
            <p v-if="step.status === 'RUNNING'" class="detail-wait">等待工具返回…</p>
            <p v-else-if="step.outputSummary && step.outputSummary !== '完成'" class="detail-text">{{ step.outputSummary }}</p>
          </template>
        </div>
      </li>
    </ol>

    <ol v-if="!pathSteps.length && rounds.length" class="research-rounds">
      <li
        v-for="round in rounds"
        :key="round.number"
        class="research-round"
        :class="{ 'round-running': round.added === null && !closed }"
      >
        <div class="round-detail">
          <span class="round-label">{{ round.number === 1 ? '首轮检索' : `第 ${round.number} 轮补查` }}</span>
          <span v-if="round.query" class="round-query">{{ round.query }}</span>
        </div>
        <span class="round-result">
          {{ round.added === null
            ? (closed ? '未完成' : '正在检索')
            : (round.added ? `新增 ${round.added} 条证据片段` : '暂无新增证据') }}
        </span>
      </li>
    </ol>
    </div>
  </section>
</template>

<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { formatDate, webUrl } from '../utils/evidence.js'

const props = defineProps({
  mode: { type: String, default: 'research' },
  steps: { type: Array, default: () => [] },
  agentSteps: { type: Array, default: () => [] },
  finished: Boolean,
  stopped: Boolean,
  failed: Boolean,
  elapsedSeconds: { type: Number, default: 0 }
})

const isQuickAnswer = computed(() => props.mode === 'qa')

const outcomeLabels = {
  REVIEW_COMPLETE: '查证已完成',
  LIMIT_REACHED: '已达查证上限',
  REPEATED_QUERY: '查证已结束 · 查询重复',
  PLAN_UNAVAILABLE: '已按现有证据整理',
  SEARCH_FAILED: '补查未完成'
}

const iconSets = {
  sliders: ['M4 21v-7 M4 10V3 M12 21v-9 M12 8V3 M20 21v-5 M20 12V3 M1 14h6 M9 8h6 M17 16h6'],
  bulb: ['M9 18h6 M10 22h4 M12 2a7 7 0 0 0-4 12.74V17h8v-2.26A7 7 0 0 0 12 2z'],
  search: ['M11 19a8 8 0 1 0 0-16 8 8 0 0 0 0 16z', 'M21 21l-4.35-4.35'],
  globe: ['M12 22a10 10 0 1 0 0-20 10 10 0 0 0 0 20z', 'M2 12h20', 'M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1-4-10 15.3 15.3 0 0 1 4-10z'],
  doc: ['M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z', 'M14 2v6h6', 'M16 13H8', 'M16 17H8', 'M10 9H8'],
  download: ['M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4', 'M7 10l5 5 5-5', 'M12 15V3'],
  spark: ['M12 2l2.4 7.4L22 12l-7.6 2.6L12 22l-2.4-7.4L2 12l7.6-2.6z'],
  x: ['M18 6 6 18', 'M6 6l12 12'],
  check: ['M20 6 9 17l-5-5']
}

const expanded = reactive({})
const manual = new Set()

const pathSteps = computed(() => {
  const seen = new Map()
  for (const step of props.agentSteps) {
    if (!step || (!step.id && !step.name)) continue
    const id = step.id || `${step.seq}-${step.name}`
    seen.set(id, { ...(seen.get(id) || {}), ...step, id })
  }
  return [...seen.values()].sort((left, right) => (left.seq ?? 0) - (right.seq ?? 0))
})

const runningStep = computed(() => pathSteps.value.find((step) => step.status === 'RUNNING'))
const open = ref(!props.finished)
const manualProcess = ref(false)

function toggleProcess() {
  open.value = !open.value
  manualProcess.value = true
}

watch(runningStep, (step) => {
  if (step) {
    open.value = true
    manualProcess.value = false
  }
})

watch(() => props.finished, (finished) => {
  if (finished && !manualProcess.value && !runningStep.value) open.value = false
})
const completedCount = computed(() => pathSteps.value.filter((step) => step.status !== 'RUNNING').length)
const toolCount = computed(() => pathSteps.value.filter((step) => step.type === 'TOOL').length)
const outcome = computed(() => props.steps.findLast((step) => step.stage === 'FINISHED'))
const closed = computed(() => Boolean(outcome.value) || props.finished || props.stopped || props.failed)

const rounds = computed(() => {
  const byNumber = new Map()
  for (const step of props.steps) {
    if (step.stage === 'FINISHED') continue
    const round = byNumber.get(step.round) || { number: step.round, query: '', added: null }
    if (step.query) round.query = step.query
    if (step.stage === 'ROUND_RESULT') round.added = step.added
    byNumber.set(step.round, round)
  }
  return [...byNumber.values()].sort((left, right) => left.number - right.number)
})

const headerTitle = computed(() => {
  if (isQuickAnswer.value) {
    if (props.stopped) return '已停止生成'
    if (props.failed) return '回答生成失败'
    if (runningStep.value || (!props.finished && !props.stopped && !props.failed && pathSteps.value.length)) return '正在生成回答…'
    if (pathSteps.value.length) return '回答完成'
    return '回答路径'
  }
  if (props.stopped) return '已停止思考'
  if (props.failed) return '思考已中断'
  if (runningStep.value || (!props.finished && !props.stopped && !props.failed && pathSteps.value.length)) return '正在深度思考…'
  if (outcome.value) return outcomeLabels[outcome.value.outcome] || '查证已完成'
  if (pathSteps.value.length) return '深度思考完成'
  return '回答路径'
})

const headerMeta = computed(() => {
  const parts = []
  if (pathSteps.value.length) {
    if (runningStep.value) parts.push(`${completedCount.value}/${pathSteps.value.length} 步`)
    else if (toolCount.value) parts.push(`调用 ${toolCount.value} 次工具`)
    if (props.elapsedSeconds) parts.push(`耗时 ${props.elapsedSeconds}s`)
  } else if (rounds.value.length) {
    parts.push(`${rounds.value.length} 轮`)
    if (props.elapsedSeconds) parts.push(`耗时 ${props.elapsedSeconds}s`)
  }
  return parts.join(' · ')
})

const baseLabels = {
  'query-rewrite': '需求梳理',
  'agent-thought': '查证思路',
  'policy-answer': '政策快速回答',
  knowledge_hybrid_search: '知识库检索',
  search_knowledge: '知识库检索',
  web_search: '搜索',
  web_fetch: '抓取网页',
  read_document_chunk: '读取原文'
}

const runningLabels = {
  'query-rewrite': '正在梳理需求…',
  'agent-thought': '正在思考…',
  'policy-answer': '正在生成回答…',
  knowledge_hybrid_search: '正在检索知识库…',
  search_knowledge: '正在检索知识库…',
  web_search: '正在搜索…',
  web_fetch: '正在抓取网页…',
  read_document_chunk: '正在读取原文…'
}

const toolNames = new Set(['search_knowledge', 'knowledge_hybrid_search', 'web_search', 'web_fetch', 'read_document_chunk'])

function stepTitle(step) {
  if (step.name === 'policy-analysis' || step.name === 'beijing-policy-analysis') {
    if (step.status === 'RUNNING') return '正在深度思考…'
    if (step.status === 'FAILED') return '深度思考失败'
    return '已完成深度思考'
  }
  if (step.name === 'policy-answer') {
    if (step.status === 'RUNNING') return '正在生成回答…'
    if (step.status === 'FAILED') return '回答生成失败'
    return '已完成政策快速回答'
  }
  const base = baseLabels[step.name] || step.title || step.name || '步骤'
  if (step.status === 'RUNNING') return runningLabels[step.name] || `正在${base}…`
  if (step.status === 'FAILED') return `${base}失败`
  if (step.name === 'agent-thought') return base
  if (step.type === 'SKILL' || toolNames.has(step.name)) return `${base}完成`
  return base
}

function iconPaths(step) {
  if (step.status === 'FAILED') return iconSets.x
  switch (step.name) {
    case 'query-rewrite': return iconSets.sliders
    case 'agent-thought': return iconSets.bulb
    case 'web_search': return iconSets.globe
    case 'search_knowledge':
    case 'knowledge_hybrid_search': return iconSets.search
    case 'web_fetch': return iconSets.download
    case 'read_document_chunk': return iconSets.doc
    default: return step.type === 'SKILL' ? iconSets.spark : iconSets.check
  }
}

function cleanInput(step) {
  const raw = String(step.inputSummary || '').trim()
  return raw.replace(/^(query|url|chunkId|documentId)=/, '')
}

function detailItems(step) {
  return Array.isArray(step.details?.items) ? step.details.items : []
}

function safeUrl(value) {
  return webUrl(value)
}

function stepSummary(step) {
  if (step.status === 'FAILED') {
    const text = String(step.outputSummary || '').replace(/^失败：/, '')
    return text.length > 60 ? `${text.slice(0, 60)}…` : text
  }
  if (step.status === 'RUNNING') {
    if (step.name === 'query-rewrite' || step.name === 'agent-thought') return ''
    const input = cleanInput(step)
    if (!input) return ''
    return step.name === 'web_fetch' ? `抓取 ${input}` : `检索词：${input}`
  }
  const detail = step.details
  if (detail?.kind === 'web_search') return detail.count ? `返回 ${detail.count} 条结果` : '未搜索到结果'
  if (detail?.kind === 'search_knowledge') return detail.count ? `命中 ${detail.count} 条政策片段` : '未检索到匹配片段'
  if (detail?.kind === 'read_document') return detail.count ? `读取 ${detail.count} 条原文片段` : '未找到片段'
  if (detail?.kind === 'web_fetch') return `已抓取 ${detail.charCount || 0} 字`
  const output = String(step.outputSummary || '').trim()
  if (!output || output === '完成') return ''
  return output.length > 72 ? `${output.slice(0, 72)}…` : output
}

function isOpen(step) {
  return Boolean(expanded[step.id])
}

function toggle(step) {
  const next = !expanded[step.id]
  expanded[step.id] = next
  if (next) manual.add(step.id)
  else manual.delete(step.id)
}

// 运行中的步骤自动展开；完成后自动折叠为一行摘要；用户手动展开/折叠的步骤保持用户选择。
watch(pathSteps, (steps) => {
  for (const step of steps) {
    if (manual.has(step.id)) continue
    expanded[step.id] = step.status === 'RUNNING'
  }
}, { deep: true, immediate: true })

const formatDuration = (ms) => (ms >= 1000 ? `${(ms / 1000).toFixed(1)}s` : `${ms}ms`)
</script>

<style scoped>
.research-progress {
  min-width: 0;
  margin: 0 0 14px;
  padding-bottom: 2px;
  border-bottom: 1px solid #eef1f5;
  color: #8b95a5;
  font-size: 13px;
}

.research-overview {
  display: flex;
  align-items: center;
  gap: 7px;
  width: 100%;
  padding: 7px 2px 10px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: #8b95a5;
  font: inherit;
  font-size: 13px;
  text-align: left;
  cursor: pointer;
}

.research-overview:hover {
  color: #1f2937;
}

.research-overview:hover .overview-title,
.research-overview:hover .overview-meta,
.research-overview:hover .overview-chevron {
  color: #1f2937;
}

.research-overview:focus-visible {
  outline: 2px solid #d1d5db;
  outline-offset: 1px;
}

.overview-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #6b7280;
  animation: overview-pulse 1.6s ease-out infinite;
}

.overview-icon {
  width: 15px;
  height: 15px;
  color: #9aa3af;
}

.overview-icon.failed {
  color: #c65b5b;
}

.overview-icon.stopped {
  color: #b0bac5;
}

.overview-title {
  color: #7b8696;
  font-size: 13.5px;
  font-weight: 500;
}

.overview-meta {
  color: #a3acb9;
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
}

.overview-chevron {
  width: 13px;
  height: 13px;
  color: #b0bac5;
  transition: transform 0.18s ease;
}

.research-overview[aria-expanded='true'] .overview-chevron {
  transform: rotate(90deg);
}

.timeline-list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.timeline-step {
  position: relative;
}

.timeline-step::before {
  position: absolute;
  top: 32px;
  bottom: -6px;
  left: 16px;
  width: 1px;
  background: #eef2f6;
  content: '';
}

.timeline-step:last-child::before {
  display: none;
}

.step-toggle {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 35px;
  padding: 5px 6px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: inherit;
  font: inherit;
  text-align: left;
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
}

.step-toggle:hover {
  background: #f9fafb;
}

.step-toggle:hover .step-title,
.step-toggle:hover .step-summary,
.step-toggle:hover .step-duration,
.step-toggle:hover .step-chevron {
  color: #1f2937;
}

.step-toggle:hover .step-icon {
  color: #4b5563;
  box-shadow: 0 0 0 1px #d1d5db;
}

.step-toggle:hover .step-icon svg {
  color: #4b5563;
}

.step-toggle:focus-visible {
  outline: 2px solid #93c5fd;
  outline-offset: 1px;
}

.step-icon {
  position: relative;
  z-index: 1;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: 0 0 22px;
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: #fff;
  color: #9aa3af;
  box-shadow: 0 0 0 1px #e5e7eb;
}

.step-icon svg {
  width: 12.5px;
  height: 12.5px;
}

.step-running .step-icon {
  color: #6b7280;
  box-shadow: 0 0 0 1px #d1d5db;
  background: #f9fafb;
}

.step-failed .step-icon {
  color: #c65b5b;
  box-shadow: 0 0 0 1px #f3d1d1;
  background: #fef7f7;
}

.spinner {
  width: 11px;
  height: 11px;
  border: 1.5px solid #e5e7eb;
  border-top-color: #6b7280;
  border-radius: 50%;
  animation: spin 0.8s linear infinite;
}

.step-title {
  flex: 0 0 auto;
  color: #7b8696;
  font-size: 13.5px;
  font-weight: 500;
  white-space: nowrap;
}

.step-running .step-title {
  color: #5b6675;
}

.step-failed .step-title {
  color: #b91c1c;
}

.step-summary {
  flex: 1 1 auto;
  min-width: 0;
  color: #a3acb9;
  font-size: 12.5px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.step-duration {
  flex: 0 0 auto;
  color: #b0bac5;
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.step-chevron {
  flex: 0 0 13px;
  width: 13px;
  height: 13px;
  color: #c0c8d2;
  transition: transform 0.18s ease, color 0.15s ease;
}

.step-toggle[aria-expanded='true'] .step-chevron {
  transform: rotate(90deg);
}

.step-body {
  margin: 0 6px 10px 30px;
  padding: 2px 0 2px 12px;
  border-left: 2px solid #eef2f6;
  color: #8b95a5;
  font-size: 13px;
  line-height: 1.65;
  overflow-wrap: anywhere;
  transition: color 0.15s ease;
}

.step-body:hover {
  color: #4b5563;
}

.detail-meta {
  margin-bottom: 7px;
  color: #9aa3af;
  font-size: 12.5px;
}

.detail-meta strong {
  color: #6b7280;
  font-weight: 600;
}

.result-list {
  display: grid;
  gap: 8px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.result-item {
  display: flex;
  gap: 6px;
  min-width: 0;
}

.result-index {
  flex: 0 0 19px;
  padding-top: 1px;
  color: #b0bac5;
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
  text-align: right;
}

.result-main {
  flex: 1 1 auto;
  min-width: 0;
}

.result-link {
  color: #5b7fa6;
  font-size: 13.5px;
  font-weight: 500;
  line-height: 1.5;
  text-decoration: none;
  transition: color 0.15s ease;
}

.result-link:hover {
  color: #111827;
  text-decoration: underline;
}

.result-link.is-text,
.result-title-text {
  color: #5b6675;
  font-size: 13.5px;
  font-weight: 500;
  line-height: 1.5;
}

.result-link .ext {
  margin-left: 3px;
  color: #a8bdd4;
  font-size: 10px;
}

.result-sub {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 8px;
  margin-top: 1px;
  color: #a3acb9;
  font-size: 12.5px;
  line-height: 1.5;
}

.result-sub span + span::before {
  margin-right: 8px;
  color: #d1d5db;
  content: '·';
}

.result-snippet {
  display: -webkit-box;
  margin: 3px 0 0;
  overflow: hidden;
  color: #8b95a5;
  font-size: 12.5px;
  line-height: 1.55;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

.fetch-preview {
  -webkit-line-clamp: 4;
}

.detail-label {
  margin-top: 6px;
  color: #a3acb9;
  font-size: 12.5px;
}

.detail-label:first-child {
  margin-top: 0;
}

.detail-text {
  margin: 2px 0 6px;
  color: #7b8696;
  white-space: pre-wrap;
}

.detail-thought {
  margin: 0;
  color: #7b8696;
  white-space: pre-wrap;
}

.detail-error {
  margin: 0;
  color: #b91c1c;
  white-space: pre-wrap;
}

.detail-wait,
.detail-empty {
  margin: 0;
  color: #a3acb9;
}

.research-rounds {
  display: grid;
  gap: 7px;
  margin: 0;
  padding: 6px 10px 12px 5px;
  list-style: none;
}

.research-round {
  position: relative;
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 2px 12px;
  padding-left: 15px;
}

.research-round::before {
  position: absolute;
  top: 6px;
  left: 0;
  width: 7px;
  height: 7px;
  border: 1px solid #7698ba;
  border-radius: 50%;
  background: #e6eff8;
  content: '';
}

.round-running::before {
  border-color: #386db4;
  background: #386db4;
  box-shadow: 0 0 0 3px #e0ebfb;
}

.round-detail {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 1px 9px;
  min-width: 0;
  font-size: 12px;
}

.round-label {
  font-weight: 600;
}

.round-query {
  color: #49627f;
  overflow-wrap: anywhere;
}

.round-result {
  color: #435e7d;
  font-size: 12px;
  white-space: nowrap;
}

@keyframes spin {
  to { transform: rotate(360deg); }
}

@keyframes overview-pulse {
  0% { box-shadow: 0 0 0 0 rgba(107, 114, 128, 0.28); }
  70% { box-shadow: 0 0 0 6px rgba(107, 114, 128, 0); }
  100% { box-shadow: 0 0 0 0 rgba(107, 114, 128, 0); }
}

@media (max-width: 640px) {
  .step-summary {
    display: none;
  }

  .step-body {
    margin-left: 12px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .overview-dot,
  .spinner {
    animation: none;
  }
}
</style>
