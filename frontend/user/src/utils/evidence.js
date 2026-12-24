// 只把可打开的网页地址显示为链接。
export function webUrl(value) {
  try {
    const url = new URL(value)
    return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password ? url.href : ''
  } catch { return '' }
}

export function evidenceLocation(value = '') {
  const location = String(value)
  if (!location) return '正文摘录'
  const page = location.match(/第\s*(\d+)\s*页/)
  if (page) return `第 ${page[1]} 页`
  // CSS选择器用于机器定位，不能作为段落序号解释。
  if (/nth-child|[>#]|\.[\w-]+|\b(?:html|body|article)\b/i.test(location)) return '网页正文摘录'
  return location
}


/** 统一把发布日期格式化为 YYYY-MM-DD；带时区的 ISO 时间按北京时间取日期。 */
export function formatDate(value) {
  const text = String(value || '').trim()
  if (!text) return ''
  if (/(?:Z|[+-]\d{2}:?\d{2})$/.test(text) && /^\d{4}-\d{2}-\d{2}[T ]/.test(text)) {
    const date = new Date(text)
    if (!Number.isNaN(date.getTime())) {
      const parts = new Intl.DateTimeFormat('en-US', {
        timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit'
      }).formatToParts(date)
      const pick = (type) => parts.find((part) => part.type === type)?.value || ''
      if (pick('year')) return `${pick('year')}-${pick('month')}-${pick('day')}`
    }
  }
  const match = text.match(/(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})/)
  if (match) return `${match[1]}-${match[2].padStart(2, '0')}-${match[3].padStart(2, '0')}`
  return text.length > 10 ? text.slice(0, 10) : text
}

const EFFECTIVENESS_LABELS = {
  EFFECTIVE: '已施行',
  NOT_YET_EFFECTIVE: '尚未施行',
  ABOLISHED: '已废止',
  UNKNOWN: '资料未收录施行或废止日期'
}

export function effectivenessText(source = {}) {
  const label = EFFECTIVENESS_LABELS[source.effectiveStatus]
  if (!label) return ''
  return source.effectiveAsOf ? `截至 ${source.effectiveAsOf}：${label}` : label
}

export function effectivenessTone(source = {}) {
  switch (source.effectiveStatus) {
    case 'EFFECTIVE': return 'effective'
    case 'NOT_YET_EFFECTIVE': return 'pending'
    case 'ABOLISHED': return 'abolished'
    default: return 'unknown'
  }
}

export function evidenceSources(sources = []) {
  if (!Array.isArray(sources)) return []
  const seen = new Set()
  return sources.filter(source => source && /^E\d+$/.test(source.id) && !seen.has(source.id) && seen.add(source.id))
    .map(source => {
      const url = webUrl(source.url || source.sourceUrl)
      return { ...source, url, title: source.title || '未命名资料',
        site: url ? new URL(url).hostname : '官方链接待补',
        label: evidenceLocation(source.location), number: source.id.slice(1) }
    })
}

export function answerWithSources(text, sources) {
  const items = evidenceSources(sources)
  if (!items.length) return text
  return `${text}\n\n依据资料：\n${items.map(source =>
    `[${source.id}] ${source.title}\n${source.url || '官方链接待补'}${source.text ? `\n原文：${source.text}` : ''}`).join('\n\n')}`
}

// 来源面板只展示正文实际引用的片段。
export function citedSources(text = '', sources = []) {
  const ids = new Set()
  for (const match of text.matchAll(/\[(E\d+(?:\s*[-–—、,，]\s*E?\d+)*)\]/g)) {
    const range = match[1].match(/^E(\d+)\s*[-–—]\s*E?(\d+)$/)
    if (range) {
      const start = Number(range[1]), end = Number(range[2])
      if (end >= start && end - start <= 20)
        for (let number = start; number <= end; number++) ids.add(`E${number}`)
    } else for (const id of match[1].split(/\s*[、,，]\s*/)) ids.add(id.startsWith('E') ? id : `E${id}`)
  }
  return evidenceSources(sources).filter(source => ids.has(source.id))
}
