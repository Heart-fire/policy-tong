<template>
  <section
    v-if="items.length"
    class="evidence-sources"
    aria-label="本次回答的依据资料"
  >
    <p v-if="showHeading" class="sources-heading">
      依据资料 <span>{{ items.length }} 条原文摘录</span>
    </p>
    <article
      v-for="source in items"
      :id="`${prefix}-${source.id}`"
      :key="source.id"
      class="source-card"
      tabindex="-1"
    >
      <div class="source-heading">
        <span class="source-number">{{ source.number }}</span>
        <a
          v-if="source.url"
          :href="source.url"
          target="_blank"
          rel="noopener noreferrer"
          >{{ source.title }} <span class="external-mark" aria-hidden="true">↗</span></a
        >
        <span v-else>{{ source.title }}</span>
      </div>
      <p class="source-meta">
        <span>{{ source.site }}</span>
        <span class="meta-dot" aria-hidden="true">·</span>
        <span>{{ source.label }}</span>
      </p>
      <p v-if="source.publishedAt" class="source-meta source-date">
        发布日期：{{ formatDate(source.publishedAt) }}
      </p>
      <p
        v-if="effectivenessText(source)"
        class="source-effectiveness"
        :class="`tone-${effectivenessTone(source)}`"
        :title="source.effectiveBasis ? `判定依据：${source.effectiveBasis}` : undefined"
      >
        {{ effectivenessText(source) }}
      </p>
      <blockquote v-if="source.text" class="source-excerpt md-content" v-html="renderMarkdown(source.text)"></blockquote>
      <p v-else class="source-meta">本次响应未包含原文摘录，可打开来源核对。</p>
    </article>
  </section>
</template>

<script setup>
import { computed } from 'vue'
import { evidenceSources, effectivenessText, effectivenessTone, formatDate } from '../utils/evidence.js'
import { renderMarkdown } from '../utils/markdown.js'
const props = defineProps({
  sources: { type: Array, default: () => [] },
  prefix: { type: String, required: true },
  showHeading: { type: Boolean, default: true }
})
const items = computed(() => evidenceSources(props.sources))
</script>

<style scoped>
.evidence-sources {
  margin-top: 20px;
  font-size: 13px;
  color: #475569;
  min-width: 0;
}
.source-date {
  color: #1d4ed8;
  font-weight: 600;
}
.sources-heading {
  color: #334155;
  font-weight: 600;
  margin-bottom: 10px;
}
.sources-heading span {
  font-weight: 400;
  font-size: 11px;
  color: #64748b;
  margin-left: 8px;
}
.source-card {
  border: 1px solid #e5e9f1;
  border-radius: 12px;
  background: #fff;
  padding: 16px 18px;
  margin-top: 9px;
  scroll-margin-block: 20px;
  overflow-wrap: anywhere;
}
.source-card:first-child {
  margin-top: 0;
}
.source-card:focus {
  outline: 2px solid #60a5fa;
  outline-offset: 2px;
}
.source-heading {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  color: #1e293b;
  font-size: 14px;
  font-weight: 600;
  line-height: 1.65;
}
.source-number {
  flex-shrink: 0;
  margin-top: 2px;
  padding: 1px 6px;
  border-radius: 5px;
  background: #eef4ff;
  color: #2563eb;
  font-size: 11px;
  font-weight: 600;
  line-height: 1.5;
}
.source-heading a {
  color: #2563eb;
}
.source-heading a:hover {
  text-decoration: underline;
}
.external-mark {
  font-size: 12px;
  font-weight: 400;
}
.source-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: #64748b;
  margin-top: 8px;
  line-height: 1.6;
}
.meta-dot {
  color: #cbd5e1;
}
.source-effectiveness {
  display: inline-flex;
  align-items: center;
  margin-top: 8px;
  padding: 2px 9px;
  border-radius: 999px;
  font-size: 12px;
  line-height: 1.6;
  border: 1px solid transparent;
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
.source-excerpt {
  white-space: normal;
  overflow-wrap: anywhere;
  margin: 12px 0;
  padding: 10px 12px;
  border-left: 3px solid #93b4f5;
  border-radius: 0 8px 8px 0;
  background: #f8fafc;
  color: #334155;
  font-size: 13px;
  line-height: 1.85;
  max-height: 220px;
  overflow-y: auto;
}
.md-content :deep(p) { margin: 0 0 8px; }
.md-content :deep(p:last-child) { margin-bottom: 0; }
.md-content :deep(h1), .md-content :deep(h2), .md-content :deep(h3), .md-content :deep(h4) {
  margin: 10px 0 6px; font-weight: 700; color: #0f172a;
}
.md-content :deep(ul), .md-content :deep(ol) { margin: 4px 0 8px; padding-left: 20px; }
.md-content :deep(.table-scroll) { overflow-x: auto; margin: 6px 0; }
.md-content :deep(table) { width: 100%; border-collapse: collapse; background: #fff; font-size: 12px; }
.md-content :deep(th), .md-content :deep(td) { padding: 5px 8px; border: 1px solid #dbe2ec; text-align: left; vertical-align: top; }
.md-content :deep(th) { background: #f1f5f9; }
a:focus-visible {
  outline: 2px solid #60a5fa;
  outline-offset: 2px;
}
</style>
