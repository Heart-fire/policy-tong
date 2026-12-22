import mermaid from 'mermaid'

let initialized = false
let sequence = 0

function ensureInitialized() {
  if (initialized) return
  mermaid.initialize({
    startOnLoad: false,
    securityLevel: 'strict',
    theme: 'default',
    fontFamily: 'inherit'
  })
  initialized = true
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
      ensureInitialized()
      const { svg } = await mermaid.render(`chat-mermaid-${Date.now()}-${sequence++}`, source)
      if (!el.contains(pre)) continue
      const wrapper = document.createElement('div')
      wrapper.className = 'mermaid-diagram'
      wrapper.innerHTML = svg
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
