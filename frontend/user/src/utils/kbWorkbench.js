// 知识库工作台一期：上传校验、索引可检索判断、任务面板状态推导与恢复标识序列化。
// 纯函数放在这里，便于 node --test 直接覆盖状态机边界。

export const UPLOAD_EXTENSIONS = ['txt', 'md', 'docx', 'pdf']
export const MAX_UPLOAD_BYTES = 20 * 1024 * 1024
export const MAX_UPLOAD_CONCURRENCY = 3
export const MAX_SCOPE_KBS = 10
export const KB_TRACK_STORAGE_KEY = 'policy_kb_upload_tracks_v1'
export const KB_SCOPE_CONFIRM_STORAGE_KEY = 'policy_kb_scope_confirm_required_v1'

// 显式选中的私有库因权限撤销被自动移出后，记录“需用户确认新范围”的标记；
// 只在用户确认新范围或主动调整范围时清除，不能把空选择静默当成默认公开库。
export function readScopeConfirmRequired(storage) {
  try { return storage?.getItem(KB_SCOPE_CONFIRM_STORAGE_KEY) === '1' } catch { return false }
}

export function writeScopeConfirmRequired(storage, required) {
  try {
    if (!storage) return
    if (required) storage.setItem(KB_SCOPE_CONFIRM_STORAGE_KEY, '1')
    else storage.removeItem(KB_SCOPE_CONFIRM_STORAGE_KEY)
  } catch { /* 存储不可用时不影响当前页面判断 */ }
}

export function uploadFileProblem(file) {
  if (!file) return '请选择要上传的文件'
  const name = String(file.name || '')
  const ext = name.includes('.') ? name.slice(name.lastIndexOf('.') + 1).toLowerCase() : ''
  if (!UPLOAD_EXTENSIONS.includes(ext)) return '仅支持 txt、md、docx、pdf 文件'
  if (file.size > MAX_UPLOAD_BYTES) return '文件大小不能超过 20MB'
  if (!(file.size > 0)) return '上传文件为空'
  return ''
}

export function formatSize(bytes) {
  if (!Number.isFinite(bytes)) return ''
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

export function groupKnowledgeBases(kbs = []) {
  const publicKbs = []
  const privateKbs = []
  for (const kb of Array.isArray(kbs) ? kbs : []) {
    if (!kb) continue
    if (kb.visibility === 'PUBLIC') publicKbs.push(kb)
    else privateKbs.push(kb)
  }
  return { publicKbs, privateKbs }
}

export function normalizeKbIds(ids = []) {
  const out = []
  for (const raw of Array.isArray(ids) ? ids : []) {
    const id = typeof raw === 'string' ? raw.trim() : ''
    if (!id || out.includes(id)) continue
    if (out.length >= MAX_SCOPE_KBS) break
    out.push(id)
  }
  return out
}

// 发送给问答接口的 kbIds 查询值；空数组表示不传，由后端使用默认公开库。
export function kbIdsQueryValue(ids = []) {
  return normalizeKbIds(ids).join(',')
}

export function findInvalidKbIds(selectedIds = [], visibleKbs = []) {
  const visible = new Set((Array.isArray(visibleKbs) ? visibleKbs : []).map((kb) => kb?.id).filter(Boolean))
  return normalizeKbIds(selectedIds).filter((id) => !visible.has(id))
}

export function isActiveStatus(status) {
  return status === 'PENDING' || status === 'PROCESSING'
}

// 与检索条件对齐：必须有已发布索引版本，且至少一个启用分块可检索。
export function hasPublishedIndex(detail) {
  return Boolean(detail && detail.versionId) && Number(detail?.enabledChunkCount ?? 0) > 0
}

// 文档列表行只有已发布版本与总分块数，用于卡片索引状态展示。
export function docListIndexView(doc = {}) {
  const status = doc?.status
  const published = Boolean(doc?.versionId) && Number(doc?.chunks ?? 0) > 0
  if (isActiveStatus(status)) {
    if (published) {
      return { key: 'reparse-active', label: '旧版本可检索 · 重新解析中', tone: 'processing', oldVersionSearchable: true }
    }
    return status === 'PENDING'
      ? { key: 'pending', label: '待处理', tone: 'pending', oldVersionSearchable: false }
      : { key: 'processing', label: '处理中', tone: 'processing', oldVersionSearchable: false }
  }
  if (status === 'COMPLETED') {
    if (published) return { key: 'ready', label: '可检索', tone: 'completed', oldVersionSearchable: false }
    return { key: 'completed-empty', label: '已完成 · 暂无可检索片段', tone: 'warning', oldVersionSearchable: false }
  }
  if (status === 'FAILED') {
    return {
      key: 'failed', label: '失败', tone: 'failed', oldVersionSearchable: published,
      note: published ? '旧版本仍可检索' : ''
    }
  }
  if (status === 'CANCELLED') {
    return {
      key: 'cancelled', label: '已取消', tone: 'cancelled', oldVersionSearchable: published,
      note: published ? '旧版本仍可检索' : ''
    }
  }
  return { key: 'unknown', label: status || '未知状态', tone: 'warning', oldVersionSearchable: false }
}

// 文档详情抽屉：以启用分块数判断已发布版本是否仍可检索。
export function docDetailIndexView(detail = {}) {
  return docListIndexView({
    status: detail?.status,
    versionId: detail?.versionId,
    chunks: detail?.enabledChunkCount ?? detail?.chunkCount
  })
}

// 推导上传任务面板的单条展示：传输阶段由前端维护，受理后以服务端文档详情为准。
export function deriveUploadTaskView(item = {}) {
  const stage = item.stage
  if (stage === 'pending') {
    return { key: 'waiting', label: '等待上传', tone: 'pending', detail: '等待开始传输文件', actions: ['cancelLocal'], tags: [] }
  }
  if (stage === 'uploading') {
    return {
      key: 'uploading', label: '上传中', tone: 'processing',
      detail: item.progressKnown ? `已传输 ${item.progress || 0}%` : '正在传输文件…',
      actions: ['cancelUpload'], tags: []
    }
  }
  if (stage === 'transfer_failed') {
    return {
      key: 'transfer_failed', label: '传输失败', tone: 'failed',
      detail: item.error || '文件未能上传到服务器，请重试', actions: ['retryUpload', 'remove'], tags: []
    }
  }
  if (stage === 'cancelled') {
    return {
      key: 'cancelled', label: '已取消', tone: 'cancelled',
      detail: item.error || '已取消上传', actions: ['retryUpload', 'remove'], tags: []
    }
  }
  if (stage !== 'accepted') {
    return { key: 'unknown', label: '未知状态', tone: 'warning', detail: '', actions: ['remove'], tags: [] }
  }

  const status = item.serverStatus
  const active = isActiveStatus(status)
  const searchable = item.searchable === true
  let view
  if (!status) {
    view = { key: 'accepted', label: '已受理', tone: 'pending', detail: '等待读取后台处理状态', actions: [] }
  } else if (active) {
    if (searchable) {
      view = {
        key: 'reparse-active', label: '旧版本可检索 · 重新解析中', tone: 'processing',
        detail: status === 'PENDING' ? '后台已受理，排队等待处理' : '后台正在解析并生成新索引',
        oldVersionSearchable: true
      }
    } else {
      view = status === 'PENDING'
        ? { key: 'pending', label: '待处理', tone: 'pending', detail: '后台已受理，排队等待处理' }
        : { key: 'processing', label: '处理中', tone: 'processing', detail: '后台正在解析并生成索引' }
    }
  } else if (status === 'COMPLETED') {
    view = searchable
      ? { key: 'ready', label: '可检索', tone: 'completed', detail: '索引已发布，可被问答检索' }
      : { key: 'completed-empty', label: '已完成 · 暂无可检索片段', tone: 'warning', detail: '未找到已发布索引或可用分块' }
  } else if (status === 'FAILED') {
    view = {
      key: 'failed', label: '解析失败', tone: 'failed',
      detail: item.errorMessage || item.taskError || '后台处理失败'
    }
  } else if (status === 'CANCELLED') {
    view = { key: 'cancelled', label: '已取消', tone: 'cancelled', detail: '后台处理已取消' }
  } else {
    view = { key: 'unknown', label: status || '状态未知', tone: 'warning', detail: '' }
  }

  if (searchable && !active && status !== 'COMPLETED') {
    view = { ...view, oldVersionSearchable: true, detail: `${view.detail}${view.detail ? '；' : ''}旧版本仍可检索` }
  }

  const tags = []
  if (item.duplicate) {
    tags.push(item.duplicateStatus === 'COMPLETED' ? '复用已有文档' : '复用已有文档 · 跟踪已有任务')
  }
  if (item.reuseTask) tags.push('跟踪已有任务')

  if (item.statusError) {
    const lastKnown = view
    return {
      ...view,
      key: 'status_unavailable', label: '状态暂时无法获取', tone: 'warning',
      detail: `上次已知状态：${lastKnown.label}`,
      lastKnownLabel: lastKnown.label, actions: ['refresh'], tags
    }
  }

  if (active) view.actions = ['cancelServer']
  else if (status === 'FAILED' || status === 'CANCELLED' || (status === 'COMPLETED' && !searchable)) view.actions = ['reparse', 'remove']
  else if (status === 'COMPLETED') view.actions = ['remove']
  else view.actions = []
  view.tags = tags
  return view
}

// 是否仍需轮询服务端：受理后尚未确认可检索，或任务仍处于待处理/处理中。
export function needsStatusPolling(item) {
  if (!item || item.stage !== 'accepted' || !item.documentId || !item.kbId) return false
  if (item.searchable === null || item.searchable === undefined) return true
  if (item.serverStatus === 'COMPLETED' || item.serverStatus === 'FAILED' || item.serverStatus === 'CANCELLED') return false
  return true
}

// 只把恢复跟踪必需的标识写入浏览器存储，不保存名称、状态或文件内容。
export function serializeTrackStore(ownerId, items = []) {
  const seen = new Set()
  const records = []
  for (const item of Array.isArray(items) ? items : []) {
    if (!needsStatusPolling(item)) continue
    const key = `${item.kbId}:${item.documentId}`
    if (seen.has(key)) continue
    seen.add(key)
    records.push({ kbId: item.kbId, documentId: item.documentId, taskId: item.taskId || null })
  }
  return { ownerId: ownerId || '', items: records }
}

export function parseTrackStore(raw) {
  if (!raw) return null
  try {
    const data = JSON.parse(raw)
    if (!data || typeof data !== 'object' || !Array.isArray(data.items)) return null
    const seen = new Set()
    const items = []
    for (const it of data.items) {
      if (!it || typeof it.kbId !== 'string' || !it.kbId || typeof it.documentId !== 'string' || !it.documentId) continue
      const key = `${it.kbId}:${it.documentId}`
      if (seen.has(key)) continue
      seen.add(key)
      items.push({
        kbId: it.kbId,
        documentId: it.documentId,
        taskId: typeof it.taskId === 'string' && it.taskId ? it.taskId : null
      })
    }
    return { ownerId: typeof data.ownerId === 'string' ? data.ownerId : '', items }
  } catch {
    return null
  }
}

export function taskErrorMessage(error, fallback) {
  return error?.response?.data?.message || error?.message || fallback
}
