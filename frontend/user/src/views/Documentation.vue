<template>
  <div class="docs-site">
    <header class="docs-header">
      <div class="docs-header-inner">
        <router-link to="/docs" class="docs-brand">
          <img class="brand-logo" src="/logo.svg" alt="政策通" />
          <span class="brand-name">政策通</span>
          <span class="brand-divider">/</span>
          <span class="brand-sub">文档</span>
        </router-link>
        <nav class="docs-top-nav" aria-label="文档导航">
          <router-link to="/docs/01-产品介绍" class="top-link">产品介绍</router-link>
          <router-link to="/docs/02-安装部署与快速开始" class="top-link">快速开始</router-link>
          <router-link to="/docs/03-总体架构" class="top-link">架构</router-link>
          <router-link to="/docs/08-API参考" class="top-link">API 参考</router-link>
          <router-link to="/" class="open-app-btn">打开应用</router-link>
        </nav>
      </div>
    </header>

    <div class="docs-layout">
      <aside class="docs-sidebar" aria-label="文档目录">
        <div v-for="group in docGroups" :key="group.label" class="doc-group">
          <h2 class="doc-group-label">{{ group.label }}</h2>
          <nav class="doc-nav">
            <router-link
              v-for="item in group.items"
              :key="item.slug"
              :to="`/docs/${item.slug}`"
              class="doc-nav-link"
              :class="{ active: activeSlug === item.slug }"
            >{{ item.title }}</router-link>
          </nav>
        </div>
        <div class="docs-sidebar-footer">
          <router-link to="/" class="docs-home-link">← 返回政策通应用</router-link>
        </div>
      </aside>

      <main class="docs-content">
        <div v-if="loading" class="docs-state">正在加载文档…</div>
        <div v-else-if="loadError" class="docs-state error" role="alert">{{ loadError }}</div>
        <article v-else class="markdown-body docs-article" @click="handleContentClick" v-html="renderedHtml"></article>
        <footer class="docs-footer">
          <span>政策通文档 · 仅作产品介绍与使用说明</span>
          <span v-if="prevDoc || nextDoc" class="docs-pager">
            <button v-if="prevDoc" type="button" @click="goDoc(prevDoc.slug)">← {{ prevDoc.title }}</button>
            <button v-if="nextDoc" type="button" @click="goDoc(nextDoc.slug)">{{ nextDoc.title }} →</button>
          </span>
        </footer>
      </main>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Marked } from 'marked'
import DOMPurify from 'dompurify'
import mermaid from 'mermaid'

const route = useRoute()
const router = useRouter()
const marked = new Marked()
mermaid.initialize({ startOnLoad: false, securityLevel: 'strict', theme: 'default', fontFamily: 'inherit' })

const docGroups = [
  {
    label: '快速开始',
    items: [
      { slug: '01-产品介绍', title: '产品介绍' },
      { slug: '02-安装部署与快速开始', title: '安装部署与快速开始' }
    ]
  },
  {
    label: '架构与流程',
    items: [
      { slug: '03-总体架构', title: '总体架构' },
      { slug: '04-文档入库与检索问答', title: '文档入库与检索问答' },
      { slug: '05-知识库与权限管理', title: '知识库与权限管理' },
      { slug: '06-异步任务与运行治理', title: '异步任务与运行治理' },
      { slug: '09-知识库文档生命周期', title: '知识库文档生命周期' },
      { slug: '10-文档详情与分块管理', title: '文档详情与分块管理' },
      { slug: '11-检索诊断与知识库评测', title: '检索诊断与知识库评测' },
      { slug: '12-快速问答性能优化', title: '快速问答性能优化' },
      { slug: '13-提示词与工具调用', title: '提示词与工具调用' },
      { slug: '14-深度思考Agent流程', title: '深度思考 Agent 全流程' }
    ]
  },
  {
    label: '评测与参考',
    items: [
      { slug: '07-评测与验证', title: '评测与验证' },
      { slug: '08-API参考', title: 'API 参考' }
    ]
  }
]
const allDocs = docGroups.flatMap((group) => group.items)
const activeSlug = computed(() => {
  const slug = Array.isArray(route.params.doc) ? route.params.doc[0] : route.params.doc
  if (!slug) return '01-产品介绍'
  try {
    return decodeURIComponent(String(slug)).replace(/\.md$/, '')
  } catch {
    return String(slug).replace(/\.md$/, '')
  }
})
const docIndex = computed(() => allDocs.findIndex((item) => item.slug === activeSlug.value))
const prevDoc = computed(() => (docIndex.value > 0 ? allDocs[docIndex.value - 1] : null))
const nextDoc = computed(() => (docIndex.value >= 0 && docIndex.value < allDocs.length - 1 ? allDocs[docIndex.value + 1] : null))

const loading = ref(true)
const loadError = ref('')
const renderedHtml = ref('')
let loadToken = 0

async function loadDoc() {
  const token = ++loadToken
  loading.value = true
  loadError.value = ''
  const slug = activeSlug.value
  try {
    const response = await fetch(`/docs-guide/${encodeURIComponent(slug)}.md`, { cache: 'no-cache' })
    if (!response.ok) throw new Error(`文档不存在：${slug}`)
    const markdown = await response.text()
    if (token !== loadToken) return
    renderedHtml.value = DOMPurify.sanitize(marked.parse(markdown))
    const heading = renderedHtml.value.match(/<h1[^>]*>(.*?)<\/h1>/i)?.[1]?.replace(/<[^>]+>/g, '') || '文档'
    document.title = `${heading} · 政策通文档`
    loading.value = false
    await nextTick()
    await renderMermaidBlocks(token)
  } catch (e) {
    if (token !== loadToken) return
    renderedHtml.value = ''
    loadError.value = e?.message || '加载文档失败'
  } finally {
    if (token === loadToken) loading.value = false
  }
}

async function renderMermaidBlocks(token) {
  const article = document.querySelector('.docs-article')
  if (!article) return
  const blocks = [...article.querySelectorAll('pre > code.language-mermaid')]
  let index = 0
  for (const code of blocks) {
    if (token !== loadToken) return
    const pre = code.parentElement
    const source = (code.textContent || '').trim()
    if (!source || !pre) continue
    try {
      const { svg } = await mermaid.render(`mermaid-svg-${Date.now()}-${index++}`, source)
      if (token !== loadToken) return
      const wrapper = document.createElement('div')
      wrapper.className = 'mermaid-diagram'
      wrapper.innerHTML = svg
      pre.replaceWith(wrapper)
    } catch (error) {
      // Mermaid 语法异常时保留原始源码块，便于排查
      console.warn('Mermaid 渲染失败', error)
    }
  }
}

function goDoc(slug) {
  if (!slug) return
  router.push(`/docs/${slug}`)
}

function handleContentClick(event) {
  const link = event.target.closest('a')
  if (!link) return
  const rawHref = link.getAttribute('href') || ''
  if (!rawHref || rawHref.startsWith('http://') || rawHref.startsWith('https://') || rawHref.startsWith('#')) {
    if (rawHref.startsWith('http')) {
      link.target = '_blank'
      link.rel = 'noopener noreferrer'
    }
    return
  }
  if (rawHref.startsWith('/')) return
  event.preventDefault()
  const cleaned = rawHref.replace(/^\.\//, '').replace(/\.md(#.*)?$/, '').split('#')[0]
  if (cleaned.startsWith('../policy-agent/') || cleaned.startsWith('evaluation/')) {
    return
  }
  router.push(`/docs/${decodeURIComponent(cleaned)}`)
}

watch(activeSlug, loadDoc, { immediate: true })
</script>

<style scoped>
.docs-site {
  min-height: 100vh;
  background: #fff;
  color: #1e293b;
  display: flex;
  flex-direction: column;
}
.docs-header {
  position: sticky;
  top: 0;
  z-index: 50;
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(12px);
  border-bottom: 1px solid #e5e9f1;
}
.docs-header-inner {
  max-width: 1320px;
  margin: 0 auto;
  padding: 12px 24px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.docs-brand {
  display: flex;
  align-items: center;
  gap: 9px;
  text-decoration: none;
}
.brand-logo { width: 30px; height: 30px; border-radius: 8px; display: block; }
.brand-name { font-size: 16px; font-weight: 600; color: #1e293b; }
.brand-divider { color: #cbd5e1; font-size: 14px; }
.brand-sub { font-size: 14px; color: #64748b; }
.docs-top-nav { display: flex; align-items: center; gap: 22px; }
.top-link { font-size: 14px; color: #64748b; text-decoration: none; }
.top-link:hover, .top-link.router-link-active { color: #2563eb; }
.open-app-btn {
  padding: 7px 14px;
  border-radius: 9px;
  background: #2563eb;
  color: #fff;
  font-size: 13px;
  text-decoration: none;
}
.open-app-btn:hover { background: #1d4ed8; color: #fff; }
.docs-layout {
  flex: 1;
  width: 100%;
  max-width: 1320px;
  margin: 0 auto;
  display: flex;
  gap: 0;
}
.docs-sidebar {
  width: 258px;
  flex: 0 0 258px;
  border-right: 1px solid #eef2f7;
  padding: 28px 18px 32px 24px;
  position: sticky;
  top: 55px;
  height: calc(100vh - 55px);
  overflow-y: auto;
}
.doc-group { margin-bottom: 20px; }
.doc-group-label {
  font-size: 12px;
  font-weight: 600;
  color: #94a3b8;
  margin: 0 0 6px;
  padding: 0 10px;
  letter-spacing: 0.02em;
}
.doc-nav { display: flex; flex-direction: column; gap: 2px; }
.doc-nav-link {
  display: block;
  padding: 7px 10px;
  border-radius: 8px;
  font-size: 13.5px;
  color: #475569;
  text-decoration: none;
  line-height: 1.5;
}
.doc-nav-link:hover { background: #f8fafc; color: #2563eb; }
.doc-nav-link.active { background: #eaf1ff; color: #2563eb; font-weight: 600; }
.docs-sidebar-footer { padding: 14px 10px 0; margin-top: 18px; border-top: 1px solid #eef2f7; }
.docs-home-link { font-size: 12.5px; color: #64748b; text-decoration: none; }
.docs-home-link:hover { color: #2563eb; }
.docs-content {
  flex: 1;
  min-width: 0;
  padding: 32px 48px 56px;
  max-width: 920px;
}
.docs-state { padding: 48px 0; color: #64748b; font-size: 14px; }
.docs-state.error { color: #b91c1c; }
.docs-article { font-size: 15px; line-height: 1.85; color: #334155; }
.docs-article :deep(h1) {
  font-size: 30px;
  font-weight: 700;
  color: #0f172a;
  margin: 0 0 18px;
  letter-spacing: -0.02em;
  line-height: 1.3;
}
.docs-article :deep(h2) {
  font-size: 21px;
  font-weight: 700;
  color: #0f172a;
  margin: 34px 0 12px;
  padding-bottom: 6px;
  border-bottom: 1px solid #eef2f7;
}
.docs-article :deep(h3) { font-size: 17px; font-weight: 600; color: #0f172a; margin: 24px 0 8px; }
.docs-article :deep(p) { margin: 0 0 14px; }
.docs-article :deep(a) { color: #2563eb; text-decoration: none; }
.docs-article :deep(a:hover) { text-decoration: underline; }
.docs-article :deep(ul), .docs-article :deep(ol) { margin: 0 0 14px; padding-left: 22px; }
.docs-article :deep(li) { margin-bottom: 5px; }
.docs-article :deep(code) {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 0.88em;
  background: #f1f5f9;
  color: #334155;
  padding: 1px 5px;
  border-radius: 4px;
}
.docs-article :deep(pre) {
  background: #0f172a;
  color: #e2e8f0;
  padding: 14px 16px;
  border-radius: 10px;
  overflow-x: auto;
  margin: 0 0 16px;
  line-height: 1.65;
}
.docs-article :deep(pre code) { background: transparent; color: inherit; padding: 0; font-size: 12.5px; }
.docs-article :deep(table) { width: 100%; border-collapse: collapse; margin: 0 0 18px; font-size: 13.5px; }
.docs-article :deep(th), .docs-article :deep(td) { border: 1px solid #e5e9f1; padding: 8px 10px; text-align: left; vertical-align: top; }
.docs-article :deep(th) { background: #f8fafc; font-weight: 600; color: #1e293b; }
.docs-article :deep(blockquote) {
  margin: 0 0 16px;
  padding: 8px 14px;
  border-left: 3px solid #93c5fd;
  background: #f8fbff;
  color: #475569;
}
.docs-article :deep(hr) { border: none; border-top: 1px solid #e5e9f1; margin: 26px 0; }
.docs-footer {
  margin-top: 40px;
  padding-top: 18px;
  border-top: 1px solid #eef2f7;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  flex-wrap: wrap;
  color: #94a3b8;
  font-size: 12px;
}
.docs-pager { display: flex; gap: 8px; }
.docs-pager button {
  border: 1px solid #e5e9f1;
  background: #fff;
  color: #475569;
  border-radius: 8px;
  padding: 6px 10px;
  font-size: 12.5px;
}
.docs-pager button:hover { border-color: #93c5fd; color: #2563eb; }
@media (max-width: 900px) {
  .docs-top-nav .top-link { display: none; }
  .docs-layout { flex-direction: column; }
  .docs-sidebar {
    width: 100%;
    flex: none;
    position: static;
    height: auto;
    border-right: none;
    border-bottom: 1px solid #eef2f7;
    padding: 16px;
  }
  .doc-group { margin-bottom: 10px; }
  .docs-content { padding: 22px 18px 40px; }
}

.docs-article :deep(.mermaid-diagram) {
  margin: 0 0 18px;
  padding: 14px;
  border: 1px solid #e5e9f1;
  border-radius: 10px;
  background: #fff;
  overflow-x: auto;
}
.docs-article :deep(.mermaid-diagram svg) { max-width: 100%; height: auto; display: block; margin: 0 auto; }
</style>
