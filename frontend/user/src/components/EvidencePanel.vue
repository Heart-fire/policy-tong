<template>
  <Teleport to="body">
    <Transition name="evidence-drawer">
      <div v-if="open" class="evidence-overlay" @click.self="emit('close')">
        <section
          ref="panel"
          class="evidence-panel"
          role="dialog"
          aria-modal="true"
          aria-labelledby="evidence-panel-title"
          tabindex="-1"
          @keydown="handleKeydown"
        >
          <header class="panel-header">
            <div class="panel-heading">
              <span class="panel-eyebrow">引用原文</span>
              <h2 id="evidence-panel-title">{{ activeSource?.title || '政策原文' }}</h2>
              <p v-if="metaParts.length" class="panel-meta">
                <span v-for="part in metaParts" :key="part.key" :class="part.className">{{ part.text }}</span>
              </p>
            </div>
            <div class="panel-actions">
              <a
                v-if="activeSource?.url"
                class="official-link"
                :href="activeSource.url"
                target="_blank"
                rel="noopener noreferrer"
              >官方原文 ↗</a>
              <button
                ref="closeButton"
                type="button"
                class="close-panel"
                aria-label="关闭原文预览"
                @click="emit('close')"
              >×</button>
            </div>
          </header>
          <nav
            v-if="sources.length > 1"
            class="source-tabs"
            aria-label="切换引用"
          >
            <span class="tabs-label">引用</span>
            <div class="tabs-list">
              <button
                v-for="source in sources"
                :key="source.id"
                type="button"
                :title="source.title"
                :aria-label="`查看引用 ${source.number}：${source.title}`"
                :aria-pressed="selectedId === source.id"
                @click="selectedId = source.id"
              >
                {{ source.number || source.id.slice(1) }}
              </button>
            </div>
          </nav>
          <div ref="bodyRef" class="panel-body">
            <p v-if="loading" class="panel-state" role="status">正在加载原文…</p>
            <p v-else-if="error" class="panel-state is-error" role="alert">{{ error }}</p>
            <template v-else-if="previewDoc">
              <article class="doc-content">
                <div
                  v-for="block in previewDoc.blocks"
                  :key="block.chunkId || `ord-${block.ordinal}`"
                  class="doc-block"
                  :class="{
                    cited: isActiveCite(block),
                    'cited-other': isOtherCite(block),
                    'kind-heading': block.kind === 'HEADING',
                    'kind-table': block.kind === 'TABLE'
                  }"
                >
                  <span v-if="citeNumbers(block).length" class="doc-cite-mark" aria-hidden="true">{{
                    citeNumbers(block).map((number) => `[${number}]`).join('')
                  }}</span>
                  <h3 v-if="block.kind === 'HEADING'" class="doc-heading">{{ block.text }}</h3>
                  <div v-else-if="block.kind === 'TABLE'" class="doc-table md-content" v-html="renderTableBlock(block.text)"></div>
                  <p v-else class="doc-paragraph">{{ block.text }}</p>
                </div>
              </article>
              <p class="panel-footnote">已高亮本次回答引用的段落，完整内容请以官方发布为准。</p>
            </template>
            <template v-else>
              <blockquote v-if="activeSource?.text" class="fallback-excerpt md-content" v-html="renderMarkdown(activeSource.text)"></blockquote>
              <p v-else class="panel-state">本次响应未包含原文摘录。</p>
              <p class="panel-footnote">
                {{
                  activeSource?.url
                    ? '当前仅展示引用片段，可点击右上角「官方原文」核对完整内容。'
                    : '当前未收录该原文的在线版本。'
                }}
              </p>
            </template>
          </div>
        </section>
      </div>
    </Transition>
  </Teleport>
</template>

<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { getDocumentPreview } from '../api'
import { effectivenessText, effectivenessTone, formatDate } from '../utils/evidence.js'
import { renderMarkdown, renderTableBlock } from '../utils/markdown.js'

const props = defineProps({
  open: Boolean,
  sources: { type: Array, default: () => [] },
  activeId: { type: String, default: '' }
})
const emit = defineEmits(['close'])

// 原文预览按版本缓存，切换引用或重复打开同一份文件不再重复请求。
const previewCache = new Map()
const previewRequests = new Map()

const selectedId = ref('')
const panel = ref(null)
const closeButton = ref(null)
const bodyRef = ref(null)
const previewDoc = ref(null)
const loading = ref(false)
const error = ref('')
let previousFocus = null
let loadToken = 0

const activeSource = computed(
  () => props.sources.find((source) => source.id === selectedId.value) || props.sources[0] || null
)

const metaParts = computed(() => {
  const source = activeSource.value
  if (!source) return []
  const parts = []
  const date = source.publishDate || source.publishedAt
  if (date) parts.push({ key: 'date', className: 'meta-date', text: `发布日期 ${formatDate(date)}` })
  if (source.documentNo) parts.push({ key: 'no', className: 'meta-chip', text: source.documentNo })
  if (source.issuingOrgans) parts.push({ key: 'organs', className: '', text: source.issuingOrgans })
  if (source.region) parts.push({ key: 'region', className: '', text: source.region })
  const effect = effectivenessText(source)
  if (effect) parts.push({ key: 'effect', className: `meta-effect tone-${effectivenessTone(source)}`, text: effect })
  return parts
})

function normalizeText(value) {
  return String(value || '').replace(/\s+/g, '')
}

function matchesSource(block, source) {
  if (!source) return false
  if (source.chunkId && block.chunkId) return source.chunkId === block.chunkId
  const blockText = normalizeText(block.text)
  const sourceText = normalizeText(source.text)
  if (!blockText || blockText !== sourceText) return false
  if (source.location && block.location) return source.location === block.location
  return true
}

function citeNumbers(block) {
  return props.sources
    .filter((source) => matchesSource(block, source))
    .map((source) => source.number || source.id)
}

function isActiveCite(block) {
  return matchesSource(block, activeSource.value)
}

function isOtherCite(block) {
  return !isActiveCite(block) && citeNumbers(block).length > 0
}

function fetchPreview(versionId) {
  if (previewCache.has(versionId)) return Promise.resolve(previewCache.get(versionId))
  if (previewRequests.has(versionId)) return previewRequests.get(versionId)
  const pending = getDocumentPreview(versionId)
    .then((data) => {
      if (!data || !Array.isArray(data.blocks)) throw new Error('invalid preview payload')
      previewCache.set(versionId, data)
      return data
    })
    .finally(() => previewRequests.delete(versionId))
  previewRequests.set(versionId, pending)
  return pending
}

async function loadActive() {
  const source = activeSource.value
  const token = ++loadToken
  error.value = ''
  if (!source || !source.versionId) {
    // 旧会话或附件资料可能没有版本标识，退回展示引用片段。
    previewDoc.value = null
    loading.value = false
    return
  }
  if (previewCache.has(source.versionId)) {
    previewDoc.value = previewCache.get(source.versionId)
    loading.value = false
    await scrollToCite()
    return
  }
  loading.value = true
  previewDoc.value = null
  try {
    const data = await fetchPreview(source.versionId)
    if (token !== loadToken) return
    previewDoc.value = data
    loading.value = false
    await scrollToCite()
  } catch {
    if (token !== loadToken) return
    previewDoc.value = null
    error.value = '原文加载失败，请稍后重试，或点击右上角「官方原文」查看。'
    loading.value = false
  }
}

async function scrollToCite() {
  await nextTick()
  const body = bodyRef.value
  if (!body) return
  const target = body.querySelector('.doc-block.cited') || body.querySelector('.doc-block.cited-other')
  if (!target) return
  const offset =
    target.getBoundingClientRect().top - body.getBoundingClientRect().top + body.scrollTop
  const top = Math.max(0, offset - Math.min(140, body.clientHeight * 0.28))
  body.scrollTo({
    top,
    behavior: window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'instant' : 'smooth'
  })
}

watch(
  () => props.open,
  async (open) => {
    if (open) {
      previousFocus = document.activeElement
      error.value = ''
      selectedId.value = props.activeId || props.sources[0]?.id || ''
      await nextTick()
      panel.value?.focus()
      await loadActive()
    } else {
      previousFocus?.focus?.()
    }
  }
)

watch(selectedId, (id, previous) => {
  if (props.open && id && id !== previous) loadActive()
})

watch(
  () => props.activeId,
  (id) => {
    if (id && props.open) selectedId.value = id
  }
)

function handleKeydown(event) {
  if (event.key === 'Escape') {
    event.preventDefault()
    emit('close')
    return
  }
  if (event.key !== 'Tab') return
  const elements = [...panel.value.querySelectorAll('button, a[href]')].filter(
    (element) => element.getClientRects().length
  )
  const first = elements[0]
  const last = elements.at(-1)
  if (event.shiftKey && document.activeElement === first) {
    event.preventDefault()
    last?.focus()
  } else if (!event.shiftKey && document.activeElement === last) {
    event.preventDefault()
    first?.focus()
  }
}
</script>

<style scoped>
.evidence-drawer-enter-active,
.evidence-drawer-leave-active {
  transition: opacity 180ms ease;
}
.evidence-drawer-enter-active .evidence-panel,
.evidence-drawer-leave-active .evidence-panel {
  transition: translate 180ms cubic-bezier(0.22, 1, 0.36, 1);
}
.evidence-drawer-enter-from,
.evidence-drawer-leave-to {
  opacity: 0;
}
.evidence-drawer-enter-from .evidence-panel,
.evidence-drawer-leave-to .evidence-panel {
  translate: 18px 0;
}
.evidence-drawer-leave-active {
  pointer-events: none;
}
.evidence-overlay {
  position: fixed;
  inset: 0;
  z-index: 100;
  display: flex;
  justify-content: flex-end;
  background: rgb(15 23 42 / 24%);
  backdrop-filter: blur(2px);
}
.evidence-panel {
  width: min(640px, 100%);
  height: 100%;
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: #fff;
  box-shadow: -12px 0 40px #0f172a1f;
  outline: none;
  font-family: var(--policy-chat-font);
}
.panel-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 20px 24px 16px;
  border-bottom: 1px solid #eef2f7;
  background: #fbfcfe;
}
.panel-heading {
  min-width: 0;
}
.panel-eyebrow {
  display: inline-block;
  margin-bottom: 6px;
  padding: 2px 9px;
  border-radius: 999px;
  background: #eef4ff;
  color: #2563eb;
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.04em;
}
h2 {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  line-height: 1.45;
  color: #0f172a;
}
.panel-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 10px;
  margin: 8px 0 0;
  color: #64748b;
  font-size: 12px;
  line-height: 1.6;
}
.meta-chip {
  padding: 1px 8px;
  border-radius: 6px;
  background: #f1f5f9;
  color: #475569;
  font-weight: 500;
}
.meta-date {
  display: inline-flex;
  align-items: center;
  padding: 2px 10px;
  border-radius: 6px;
  background: #eff6ff;
  color: #1d4ed8;
  font-size: 13px;
  font-weight: 600;
  letter-spacing: 0.01em;
}
.meta-effect {
  padding: 1px 9px;
  border-radius: 999px;
  border: 1px solid transparent;
  font-size: 12px;
}
.tone-effective {
  color: #166534;
  background: #f0fdf4;
  border-color: #bbf7d0;
}
.tone-pending {
  color: #9a3412;
  background: #fff7ed;
  border-color: #fed7aa;
}
.tone-abolished {
  color: #991b1b;
  background: #fef2f2;
  border-color: #fecaca;
}
.tone-unknown {
  color: #475569;
  background: #f8fafc;
  border-color: #e2e8f0;
}
.panel-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
.official-link {
  padding: 6px 10px;
  border-radius: 8px;
  color: #2563eb;
  font-size: 12px;
  font-weight: 500;
  text-decoration: none;
  white-space: nowrap;
}
.official-link:hover {
  background: #eef4ff;
}
.close-panel {
  display: grid;
  place-items: center;
  flex-shrink: 0;
  width: 30px;
  height: 30px;
  padding: 0;
  background: transparent;
  color: #64748b;
  border: 0;
  border-radius: 6px;
  cursor: pointer;
  font-size: 22px;
  line-height: 1;
  transition: color 0.15s;
}
.close-panel:hover {
  color: #1e293b;
}
.source-tabs {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 24px 0;
}
.tabs-label {
  flex-shrink: 0;
  font-size: 11px;
  color: #94a3b8;
}
.tabs-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  min-width: 0;
}
.source-tabs button {
  min-width: 34px;
  height: 30px;
  padding: 0 10px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  color: #475569;
  font-size: 12px;
  font-weight: 500;
  line-height: 1;
  cursor: pointer;
  transition:
    border-color 0.15s,
    color 0.15s,
    background 0.15s;
}
.source-tabs button:hover {
  border-color: #93b4f5;
  color: #2563eb;
}
.source-tabs button[aria-pressed='true'] {
  color: #fff;
  background: #2563eb;
  border-color: #2563eb;
}
.panel-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 18px 24px 32px;
}
.panel-state {
  margin: 24px 0;
  color: #64748b;
  font-size: 14px;
  text-align: center;
}
.panel-state.is-error {
  color: #b42336;
}
.doc-content {
  display: flow-root;
}
.doc-block {
  position: relative;
  margin: 0 -12px;
  padding: 5px 12px;
  border-radius: 8px;
  color: #1f2937;
}
.doc-block.cited {
  margin-block: 8px;
  padding: 12px 14px;
  background: #fff5cc;
  box-shadow: inset 3px 0 0 #f59e0b;
  border-radius: 0 10px 10px 0;
}
.doc-block.cited-other {
  margin-block: 6px;
  padding: 9px 12px;
  background: #f3f7ff;
  box-shadow: inset 3px 0 0 #93b4f5;
  border-radius: 0 10px 10px 0;
}
.doc-cite-mark {
  float: right;
  margin: 2px 0 4px 10px;
  padding: 1px 7px;
  border-radius: 999px;
  background: #fde68a;
  color: #92400e;
  font-size: 12px;
  font-weight: 600;
  line-height: 1.6;
}
.doc-block.cited-other .doc-cite-mark {
  background: #dbeafe;
  color: #1d4ed8;
}
.doc-heading {
  margin: 22px 0 6px;
  color: #0f172a;
  font-size: 17px;
  font-weight: 700;
  line-height: 1.55;
}
.doc-block:first-child .doc-heading {
  margin-top: 4px;
}
.doc-paragraph {
  margin: 0;
  font-size: 15px;
  line-height: 1.95;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.doc-table {
  margin: 8px 0;
  padding: 10px 12px;
  border: 1px solid #e5e9f1;
  border-radius: 8px;
  background: #f8fafc;
  color: #334155;
  font-size: 13px;
  line-height: 1.8;
  overflow-x: auto;
}
.fallback-excerpt {
  margin: 0 0 14px;
  padding: 14px 16px;
  border-radius: 0 10px 10px 0;
  background: #fff5cc;
  box-shadow: inset 3px 0 0 #f59e0b;
  color: #1f2937;
  font-size: 15px;
  line-height: 1.95;
  overflow-wrap: anywhere;
}
.md-content :deep(h1),
.md-content :deep(h2),
.md-content :deep(h3),
.md-content :deep(h4) {
  margin: 14px 0 8px;
  color: #0f172a;
  font-weight: 700;
  line-height: 1.5;
}
.md-content :deep(h1) { font-size: 20px; }
.md-content :deep(h2) { font-size: 18px; }
.md-content :deep(h3) { font-size: 16px; }
.md-content :deep(h4) { font-size: 15px; }
.md-content :deep(p) { margin: 0 0 10px; line-height: 1.9; }
.md-content :deep(p:last-child) { margin-bottom: 0; }
.md-content :deep(strong) { color: #0f172a; font-weight: 700; }
.md-content :deep(ul),
.md-content :deep(ol) { margin: 6px 0 10px; padding-left: 22px; line-height: 1.9; }
.md-content :deep(li) { margin: 3px 0; }
.md-content :deep(blockquote) {
  margin: 8px 0;
  padding: 6px 12px;
  border-left: 3px solid #cbd5e1;
  color: #475569;
}
.md-content :deep(code) {
  padding: 1px 5px;
  border-radius: 4px;
  background: rgba(15, 23, 42, 0.06);
  font-size: 0.92em;
}
.md-content :deep(pre) {
  margin: 8px 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: #f1f5f9;
  overflow-x: auto;
}
.md-content :deep(.table-scroll) { margin: 8px 0; overflow-x: auto; }
.md-content :deep(table) {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
  line-height: 1.7;
  background: #fff;
}
.md-content :deep(th),
.md-content :deep(td) {
  padding: 6px 10px;
  border: 1px solid #dbe2ec;
  text-align: left;
  vertical-align: top;
}
.md-content :deep(th) { background: #f1f5f9; font-weight: 600; color: #0f172a; }
.md-content :deep(a) { color: #2563eb; text-decoration: underline; }
.panel-footnote {
  margin: 22px 0 0;
  padding-top: 12px;
  border-top: 1px solid #eef2f7;
  color: #94a3b8;
  font-size: 12px;
  line-height: 1.7;
}
button:focus-visible,
a:focus-visible {
  outline: 2px solid #60a5fa;
  outline-offset: 2px;
}
@media (max-width: 640px) {
  .evidence-overlay {
    align-items: flex-end;
  }
  .evidence-panel {
    width: 100%;
    height: min(86dvh, 820px);
    border-radius: 18px 18px 0 0;
  }
  .panel-header {
    padding: 16px 18px 14px;
  }
  .source-tabs {
    padding: 12px 18px 0;
  }
  .panel-body {
    padding: 14px 18px 24px;
  }
}
</style>
