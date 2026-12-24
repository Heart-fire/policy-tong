import mermaid from 'mermaid'

let initialized = false
let sequence = 0

const LEGEND = [
  ['start', '开始', '#dcfce7', '#16a34a'],
  ['step', '办理步骤', '#eff6ff', '#60a5fa'],
  ['decision', '判断', '#fff7ed', '#f59e0b'],
  ['end', '结束/结果', '#ccfbf1', '#0d9488']
]

function ensureInitialized() {
  if (initialized) return
  mermaid.initialize({
    startOnLoad: false,
    securityLevel: 'strict',
    theme: 'base',
    fontFamily: 'inherit',
    themeVariables: {
      fontFamily: 'inherit',
      fontSize: '14px',
      primaryColor: '#eff6ff',
      primaryBorderColor: '#60a5fa',
      primaryTextColor: '#1e3a8a',
      lineColor: '#94a3b8',
      secondaryColor: '#fff7ed',
      tertiaryColor: '#f0fdf4',
      clusterBkg: '#f8fafc',
      clusterBorder: '#cbd5e1',
      edgeLabelBackground: '#ffffff'
    },
    themeCSS: `
      .node .label-container { rx: 8px; ry: 8px; }
      .node .nodeLabel { font-weight: 600; }
      .node .nodeLabel p { margin: 0; line-height: 1.45; }
      .node.mm-start .label-container { fill: #dcfce7 !important; stroke: #16a34a !important; stroke-width: 1.5px !important; }
      .node.mm-start .nodeLabel { color: #14532d !important; }
      .node.mm-step .label-container { fill: #eff6ff !important; stroke: #60a5fa !important; stroke-width: 1.5px !important; }
      .node.mm-step .nodeLabel { color: #1e3a8a !important; }
      .node.mm-decision .label-container { fill: #fff7ed !important; stroke: #f59e0b !important; stroke-width: 1.5px !important; }
      .node.mm-decision .nodeLabel { color: #9a3412 !important; }
      .node.mm-end .label-container { fill: #ccfbf1 !important; stroke: #0d9488 !important; stroke-width: 1.5px !important; }
      .node.mm-end .nodeLabel { color: #134e4a !important; }
      path.flowchart-link { stroke: #94a3b8 !important; stroke-width: 1.6px !important; }
      .cluster rect { fill: #f8fafc !important; stroke: #cbd5e1 !important; }
    `,
    flowchart: {
      curve: 'basis',
      padding: 12,
      nodeSpacing: 36,
      rankSpacing: 44,
      useMaxWidth: true,
      htmlLabels: true,
      wrappingWidth: 240
    }
  })
  initialized = true
}

function nodeKey(group) {
  const match = /-flowchart-(.+?)-\d+$/.exec(group.id || '')
  return match ? match[1] : null
}

/** 按节点角色自动上色：判断（菱形/问句）、开始（无入边）、结束（无出边）、普通步骤。 */
function decorateSvg(svg) {
  const groups = [...svg.querySelectorAll('g.node')]
  const kinds = new Set()
  if (!groups.length) return kinds
  const indegree = new Map()
  const outdegree = new Map()
  const bump = (map, key) => map.set(key, (map.get(key) || 0) + 1)
  for (const path of svg.querySelectorAll('path[data-id]')) {
    const match = /^L_(.+?)_(.+?)_\d+$/.exec(path.getAttribute('data-id') || '')
    if (!match) continue
    bump(outdegree, match[1])
    bump(indegree, match[2])
  }
  for (const group of groups) {
    const key = nodeKey(group)
    const shape = group.querySelector('.label-container')
    const tag = shape ? shape.tagName.toLowerCase() : ''
    const label = (group.querySelector('.nodeLabel')?.textContent || '').trim()
    const inCount = key ? (indegree.get(key) || 0) : 0
    const outCount = key ? (outdegree.get(key) || 0) : 0
    let kind = 'step'
    if (tag === 'polygon' || /[？?]\s*$/.test(label)) kind = 'decision'
    else if (inCount === 0) kind = 'start'
    else if (outCount === 0) kind = 'end'
    group.classList.add(`mm-${kind}`)
    kinds.add(kind)
  }
  return kinds
}

function appendLegend(wrapper, kinds) {
  if (!kinds || !kinds.size) return
  const legend = document.createElement('div')
  legend.className = 'mermaid-legend'
  legend.setAttribute('aria-hidden', 'true')
  legend.style.cssText = 'display:flex;flex-wrap:wrap;gap:12px;justify-content:center;margin-top:10px;font-size:12px;color:#64748b;'
  for (const [kind, label, background, border] of LEGEND) {
    if (!kinds.has(kind)) continue
    const item = document.createElement('span')
    item.style.cssText = 'display:inline-flex;align-items:center;gap:5px;'
    const dot = document.createElement('span')
    dot.style.cssText = `width:10px;height:10px;border-radius:3px;border:1.5px solid ${border};background:${background};display:inline-block;`
    item.append(dot, document.createTextNode(label))
    legend.append(item)
  }
  wrapper.append(legend)
}

/** 渲染 Mermaid 到容器：统一配色、语义着色与图例。 */
export async function renderMermaidInto(wrapper, source, idPrefix = 'chat-mermaid') {
  ensureInitialized()
  const clean = String(source || '').trim()
  if (!clean) return false
  const id = `${idPrefix}-${Date.now()}-${sequence++}`
  const { svg } = await mermaid.render(id, clean)
  wrapper.innerHTML = svg
  const svgEl = wrapper.querySelector('svg')
  const kinds = svgEl ? decorateSvg(svgEl) : new Set()
  appendLegend(wrapper, kinds)
  return true
}

async function renderBlocks(el, binding) {
  const value = binding?.value
  const enabled = typeof value === 'object' ? value?.enabled !== false : Boolean(value)
  if (!enabled) return
  const blocks = [...el.querySelectorAll('pre > code.language-mermaid')]
  for (const code of blocks) {
    const pre = code.parentElement
    if (!pre || pre.dataset.mermaidRendering === 'true' || pre.dataset.mermaidFailed === 'true') continue
    const source = (code.textContent || '').trim()
    if (!source) continue
    pre.dataset.mermaidRendering = 'true'
    try {
      const wrapper = document.createElement('div')
      wrapper.className = 'mermaid-diagram'
      await renderMermaidInto(wrapper, source, 'chat-mermaid')
      if (!el.contains(pre)) continue
      pre.replaceWith(wrapper)
    } catch (error) {
      console.warn('Mermaid 渲染失败', error)
      delete pre.dataset.mermaidRendering
      pre.dataset.mermaidFailed = 'true'
      pre.classList.add('mermaid-error')
    }
  }
}

/** 回答气泡内的 Mermaid 渲染指令：流式期间保留源码块，消息结束后再异步渲染为 SVG。 */
export const vMermaid = {
  mounted: renderBlocks,
  updated: renderBlocks
}
