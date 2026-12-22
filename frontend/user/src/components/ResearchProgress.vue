<template>
  <details class="research-progress" aria-label="回答路径">
    <summary class="research-heading">
      <span class="research-label">
        <ElIcon class="research-arrow" aria-hidden="true"><ArrowRight /></ElIcon>
        回答路径
      </span>
      <span class="research-status" role="status">{{ summaryText }}</span>
    </summary>
    <ol v-if="pathSteps.length" class="agent-steps">
      <li
        v-for="step in pathSteps"
        :key="step.id"
        class="agent-step"
        :class="`step-${(step.status || 'completed').toLowerCase()}`"
      >
        <div class="step-head">
          <span class="step-type" :class="`type-${(step.type || '').toLowerCase()}`">{{ typeLabel(step.type) }}</span>
          <span class="step-title">{{ step.title || step.name }}</span>
          <span class="step-state">{{ stateLabel(step.status) }}</span>
          <span v-if="step.durationMs > 0" class="step-duration">{{ formatDuration(step.durationMs) }}</span>
        </div>
        <p v-if="step.inputSummary" class="step-detail">输入：{{ step.inputSummary }}</p>
        <p v-if="step.outputSummary" class="step-detail">结果：{{ step.outputSummary }}</p>
      </li>
    </ol>
    <ol v-if="rounds.length && !pathSteps.length" class="research-rounds">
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
  </details>
</template>

<script setup>
import { computed } from 'vue'
import { ElIcon } from 'element-plus'
import { ArrowRight } from '@element-plus/icons-vue'

const props = defineProps({
  steps: { type: Array, default: () => [] },
  agentSteps: { type: Array, default: () => [] },
  finished: Boolean,
  stopped: Boolean,
  failed: Boolean,
  elapsedSeconds: { type: Number, default: 0 }
})

const outcomeLabels = {
  REVIEW_COMPLETE: '查证已完成',
  LIMIT_REACHED: '已达查证上限',
  REPEATED_QUERY: '查证已结束 · 查询重复',
  PLAN_UNAVAILABLE: '已按现有证据整理',
  SEARCH_FAILED: '补查未完成'
}

const typeLabels = {
  SKILL: '技能',
  TOOL: '工具',
  RETRIEVAL: '检索',
  LLM: '模型'
}

const stateLabels = {
  RUNNING: '进行中',
  COMPLETED: '已完成',
  FAILED: '失败'
}

const outcome = computed(() => props.steps.findLast((step) => step.stage === 'FINISHED'))
const closed = computed(() => !!outcome.value || props.finished || props.stopped || props.failed)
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

const pathSteps = computed(() => {
  const seen = new Map()
  for (const step of props.agentSteps) {
    if (!step?.id) continue
    seen.set(step.id, { ...(seen.get(step.id) || {}), ...step })
  }
  return [...seen.values()]
})

const statusText = computed(() => {
  if (outcome.value) return outcomeLabels[outcome.value.outcome] || '查证已结束'
  if (props.stopped) return '查证已停止'
  if (props.failed || props.finished) return '查证已中断'
  return rounds.value.at(-1)?.added === null ? '查证中' : '正在核对证据'
})

const summaryText = computed(() => {
  if (!pathSteps.value.length) return `${rounds.value.length} 轮 · ${statusText.value}`
  const skillCount = pathSteps.value.filter((step) => step.type === 'SKILL').length
  const toolCount = pathSteps.value.filter((step) => step.type === 'TOOL').length
  const retrievalCount = pathSteps.value.filter((step) => step.type === 'RETRIEVAL').length
  const parts = []
  if (skillCount) parts.push(`${skillCount} 个技能`)
  if (toolCount) parts.push(`调用 ${toolCount} 次工具`)
  if (retrievalCount) parts.push(`检索 ${retrievalCount} 次`)
  if (props.elapsedSeconds) parts.push(`耗时 ${props.elapsedSeconds}s`)
  const running = pathSteps.value.some((step) => step.status === 'RUNNING')
  if (running) parts.push('进行中')
  else if (props.stopped) parts.push('已停止')
  else if (props.failed) parts.push('已中断')
  return parts.join(' · ') || '已完成'
})

const typeLabel = (type) => typeLabels[type] || '步骤'
const stateLabel = (status) => stateLabels[status] || '已完成'
const formatDuration = (ms) => (ms >= 1000 ? `${(ms / 1000).toFixed(1)}s` : `${ms}ms`)
</script>

<style scoped>
.research-progress {
  min-width: 0;
  margin-bottom: 12px;
  border-bottom: 1px solid #e5ebf4;
  color: #244164;
}

.research-heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 12px;
  width: fit-content;
  max-width: 100%;
  padding: 7px 5px 8px 0;
  border-radius: 5px;
  cursor: pointer;
  list-style: none;
}

.research-heading::-webkit-details-marker {
  display: none;
}

.research-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: #193456;
  font-size: 13px;
  font-weight: 650;
}

.research-heading:hover .research-label {
  color: #2563eb;
}

.research-progress[open] .research-arrow {
  transform: rotate(90deg);
}

.research-status,
.round-result {
  color: #435e7d;
  font-size: 12px;
}

.agent-steps {
  display: grid;
  gap: 9px;
  margin: 0;
  padding: 6px 10px 12px 5px;
  list-style: none;
}

.agent-step {
  position: relative;
  padding: 8px 10px 8px 14px;
  border: 1px solid #e4ecf6;
  border-radius: 8px;
  background: #f8fbff;
}

.agent-step::before {
  position: absolute;
  top: 14px;
  left: 5px;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: #7ca2cb;
  content: '';
}

.agent-step.step-running {
  border-color: #bfd6f2;
  background: #f2f8ff;
}

.agent-step.step-failed {
  border-color: #f3c7c7;
  background: #fff7f7;
}

.step-head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 3px 8px;
  font-size: 12px;
  line-height: 1.6;
}

.step-type {
  flex: 0 0 auto;
  padding: 1px 6px;
  border-radius: 4px;
  background: #e8f0fb;
  color: #2b5b92;
  font-size: 11px;
  font-weight: 600;
}

.step-type.type-tool {
  background: #eaf4ec;
  color: #2e6b41;
}

.step-type.type-skill {
  background: #f0ecfb;
  color: #5b4797;
}

.step-type.type-retrieval {
  background: #fff1e6;
  color: #9a5319;
}

.step-title {
  color: #1a3452;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.step-state {
  color: #5b7695;
}

.step-running .step-state {
  color: #2563eb;
}

.step-failed .step-state {
  color: #c24141;
}

.step-duration {
  margin-left: auto;
  color: #516b89;
  font-variant-numeric: tabular-nums;
}

.step-detail {
  margin: 3px 0 0;
  color: #4a6480;
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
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
  white-space: nowrap;
}
</style>
