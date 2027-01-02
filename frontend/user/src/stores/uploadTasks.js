// 知识库上传任务共享状态：跨站内路由、跨切库与分页持续跟踪。
// 任务事实以服务端为准：受理后只轮询已受理且未结束的任务；浏览器只持久化恢复所需的标识。
import { reactive, markRaw } from 'vue'
import {
  uploadKnowledgeDocument,
  getKnowledgeDocument,
  reparseKnowledgeDocument,
  cancelKnowledgeDocument,
  listKnowledgeBases
} from '../api'
import {
  KB_TRACK_STORAGE_KEY,
  MAX_UPLOAD_CONCURRENCY,
  deriveUploadTaskView,
  hasPublishedIndex,
  needsStatusPolling,
  serializeTrackStore,
  parseTrackStore,
  taskErrorMessage
} from '../utils/kbWorkbench.js'

export const uploadTaskState = reactive({
  ownerId: '',
  ready: false,
  tasks: [],
  panelOpen: false,
  listVersion: 0
})

const localFiles = new Map()
const uploadAborters = new Map()
let pollTimer = null
let pollBusy = false
let localSeq = 0
const POLL_INTERVAL_MS = 2000

function nextLocalId() {
  localSeq += 1
  return `upload-${Date.now()}-${localSeq}`
}

function storageGet() {
  try { return window.localStorage.getItem(KB_TRACK_STORAGE_KEY) } catch { return null }
}
function storageSet(value) {
  try { window.localStorage.setItem(KB_TRACK_STORAGE_KEY, value) } catch { /* 存储不可用不影响当前会话 */ }
}
function storageRemove() {
  try { window.localStorage.removeItem(KB_TRACK_STORAGE_KEY) } catch { /* ignore */ }
}

function bumpList() {
  uploadTaskState.listVersion += 1
}

function persist() {
  if (!uploadTaskState.ownerId) return
  const snapshot = serializeTrackStore(uploadTaskState.ownerId, uploadTaskState.tasks)
  if (snapshot.items.length) storageSet(JSON.stringify(snapshot))
  else storageRemove()
}

function findTask(idOrItem) {
  if (idOrItem && typeof idOrItem === 'object') return idOrItem
  return uploadTaskState.tasks.find((item) => item.localId === idOrItem) || null
}

function stopPolling() {
  if (pollTimer) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
}

function ensurePolling() {
  if (pollTimer || !uploadTaskState.ownerId) return
  if (!uploadTaskState.tasks.some((item) => needsStatusPolling(item))) return
  pollTimer = window.setTimeout(async () => {
    pollTimer = null
    await pollOnce()
    if (uploadTaskState.ownerId && uploadTaskState.tasks.some((item) => needsStatusPolling(item))) {
      ensurePolling()
    }
  }, POLL_INTERVAL_MS)
}

async function pollOnce() {
  if (pollBusy) return
  pollBusy = true
  try {
    const targets = uploadTaskState.tasks.filter((item) => needsStatusPolling(item) && !item.detailLoading).slice(0, 20)
    await Promise.all(targets.map((item) => refreshTask(item)))
  } finally {
    pollBusy = false
  }
}

function applyDetail(item, detail) {
  if (!detail) return
  const previousKey = deriveUploadTaskView(item).key
  if (detail.title) item.title = detail.title
  if (detail.fileName) item.fileName = detail.fileName
  if (detail.status) item.serverStatus = detail.status
  item.taskStatus = detail.taskStatus || null
  item.attempts = Number(detail.attempts) || 0
  item.taskError = detail.taskError || ''
  item.errorMessage = detail.errorMessage || ''
  item.versionId = detail.versionId || null
  item.chunkCount = Number(detail.chunkCount) || 0
  item.enabledChunkCount = Number(detail.enabledChunkCount) || 0
  item.searchable = hasPublishedIndex(detail)
  if (detail.taskId) {
    if (item.taskId && detail.taskId !== item.taskId) item.taskReplaced = true
    item.taskId = detail.taskId
  }
  item.statusError = ''
  item.actionError = ''
  item.restoring = false
  const nextKey = deriveUploadTaskView(item).key
  if (previousKey !== nextKey) bumpList()
}

async function refreshTask(item) {
  if (!item || item.stage !== 'accepted' || !item.documentId) return
  if (item.detailLoading) return
  item.detailLoading = true
  try {
    const detail = await getKnowledgeDocument(item.kbId, item.documentId)
    applyDetail(item, detail)
  } catch (error) {
    const status = error?.response?.status
    if (status === 403 || status === 404) {
      // 权限被撤销或文档/知识库已删除：不再展示该私有库任务详情。
      removeTaskInternal(item.localId)
      bumpList()
      return
    }
    // 查询异常保留最近一次已知状态，不能误标为解析失败。
    item.statusError = taskErrorMessage(error, '状态查询失败')
  } finally {
    item.detailLoading = false
  }
  persist()
  ensurePolling()
}

function applyUploadResult(item, result) {
  item.stage = 'accepted'
  item.documentId = result.documentId
  item.taskId = result.taskId || item.taskId || null
  if (result.title) item.title = result.title
  if (result.fileName) item.fileName = result.fileName
  item.serverStatus = result.status || 'PENDING'
  item.taskStatus = result.status || null
  item.duplicate = Boolean(result.duplicate)
  item.duplicateStatus = result.duplicate ? (result.status || null) : null
  item.searchable = null
  item.statusError = ''
  item.actionError = ''
  item.error = ''
  item.progress = 0
  item.progressKnown = false
  item.restoring = false
  item.acceptedAt = Date.now()
  bumpList()
  persist()
  ensurePolling()
  // 立即读取一次文档详情，确认是否已可检索（重复上传已完成文档时 taskId 为空）。
  refreshTask(item)
}

async function runUpload(item) {
  const file = localFiles.get(item.localId)
  if (!file) {
    item.stage = 'transfer_failed'
    item.error = '原文件已失效，请重新选择文件上传'
    return
  }
  item.stage = 'uploading'
  item.progress = 0
  item.progressKnown = false
  item.error = ''
  item.actionError = ''
  const controller = new AbortController()
  uploadAborters.set(item.localId, controller)
  try {
    const result = await uploadKnowledgeDocument(item.kbId, file, item.title || undefined, {
      signal: controller.signal,
      onUploadProgress: (event) => {
        if (!event || !(event.total > 0) || !Number.isFinite(event.loaded)) return
        item.progress = Math.max(0, Math.min(100, Math.round((event.loaded / event.total) * 100)))
        item.progressKnown = true
      }
    })
    uploadAborters.delete(item.localId)
    if (!uploadTaskState.tasks.includes(item)) return
    applyUploadResult(item, result)
  } catch (error) {
    uploadAborters.delete(item.localId)
    if (!uploadTaskState.tasks.includes(item)) return
    const aborted = controller.signal.aborted
      || error?.code === 'ERR_CANCELED'
      || error?.name === 'CanceledError'
      || error?.name === 'AbortError'
    if (aborted) {
      item.stage = 'cancelled'
      item.error = '已取消上传'
    } else {
      item.stage = 'transfer_failed'
      item.error = taskErrorMessage(error, '上传失败，请重试')
    }
    item.progress = 0
    item.progressKnown = false
  } finally {
    if (item.stage !== 'uploading' && uploadTaskState.tasks.includes(item)) pumpUploads()
  }
}

function pumpUploads() {
  let active = uploadTaskState.tasks.filter((item) => item.stage === 'uploading').length
  for (const item of uploadTaskState.tasks) {
    if (active >= MAX_UPLOAD_CONCURRENCY) break
    if (item.stage === 'pending' && localFiles.has(item.localId)) {
      active += 1
      runUpload(item)
    }
  }
}

/** 把选中的文件加入上传队列；目标知识库在加入时固定。 */
export function enqueueUploads(kb, files = [], options = {}) {
  if (!kb?.id || !uploadTaskState.ownerId) return []
  const list = Array.from(files || [])
  const singleTitle = list.length === 1 ? String(options.title || '').trim() : ''
  const added = []
  for (const file of list) {
    if (!file) continue
    const localId = nextLocalId()
    localFiles.set(localId, markRaw(file))
    const item = {
      localId,
      kbId: kb.id,
      kbName: kb.name || '',
      fileName: file.name || '',
      title: singleTitle,
      stage: 'pending',
      progress: 0,
      progressKnown: false,
      error: '',
      actionError: '',
      statusError: ''
    }
    uploadTaskState.tasks.push(item)
    added.push(item)
  }
  if (added.length) {
    uploadTaskState.panelOpen = true
    bumpList()
    pumpUploads()
  }
  return added
}

/** 取消任务：传输前移出队列，传输中中止请求，受理后调用服务端取消接口。 */
export async function cancelUploadTask(localId) {
  const item = findTask(localId)
  if (!item) return
  if (item.stage === 'pending') {
    removeTaskInternal(localId)
    bumpList()
    return
  }
  if (item.stage === 'uploading') {
    uploadAborters.get(localId)?.abort()
    return
  }
  if (item.stage === 'accepted') {
    if (!item.documentId) return
    item.actionBusy = 'cancel'
    item.actionError = ''
    try {
      await cancelKnowledgeDocument(item.kbId, item.documentId)
      item.serverStatus = 'CANCELLED'
      item.taskStatus = 'CANCELLED'
      bumpList()
      persist()
      await refreshTask(item)
    } catch (error) {
      item.actionError = taskErrorMessage(error, '取消处理失败')
    } finally {
      item.actionBusy = ''
    }
  }
}

/** 传输失败/传输已取消后重传同一文件。 */
export function retryUploadTask(localId) {
  const item = findTask(localId)
  if (!item) return
  if (!localFiles.has(item.localId)) {
    item.actionError = '原文件已不在内存，请重新选择文件上传'
    return
  }
  if (!['transfer_failed', 'cancelled'].includes(item.stage)) return
  item.stage = 'pending'
  item.error = ''
  item.actionError = ''
  item.progress = 0
  item.progressKnown = false
  pumpUploads()
}

/** 解析失败/已取消/无可检索片段时重新解析；重复点击复用服务端活跃任务。 */
export async function reparseUploadTask(localId) {
  const item = findTask(localId)
  if (!item || item.stage !== 'accepted' || !item.documentId) return
  item.actionBusy = 'reparse'
  item.actionError = ''
  try {
    const result = await reparseKnowledgeDocument(item.kbId, item.documentId)
    item.taskId = result.taskId || item.taskId || null
    item.serverStatus = result.status || 'PENDING'
    item.taskStatus = result.status || null
    item.duplicate = false
    item.duplicateStatus = null
    item.reuseTask = Boolean(result.duplicate)
    if (result.title) item.title = result.title
    item.taskError = ''
    item.errorMessage = ''
    item.statusError = ''
    item.taskReplaced = false
    bumpList()
    persist()
    ensurePolling()
    await refreshTask(item)
  } catch (error) {
    item.actionError = taskErrorMessage(error, '提交重新解析失败')
  } finally {
    item.actionBusy = ''
  }
}

/** 手动刷新单个任务状态。 */
export async function refreshUploadTask(localId) {
  const item = findTask(localId)
  if (!item || item.stage !== 'accepted') return
  await refreshTask(item)
}

export function toggleTaskPanel(open = undefined) {
  uploadTaskState.panelOpen = typeof open === 'boolean' ? open : !uploadTaskState.panelOpen
}

function removeTaskInternal(localId, options = {}) {
  const index = uploadTaskState.tasks.findIndex((item) => item.localId === localId)
  if (index >= 0) uploadTaskState.tasks.splice(index, 1)
  localFiles.delete(localId)
  uploadAborters.delete(localId)
  if (!uploadTaskState.tasks.length) uploadTaskState.panelOpen = false
  if (!options.skipPersist) persist()
}

export function removeUploadTask(localId) {
  const item = findTask(localId)
  if (!item) return
  if (item.stage === 'uploading') uploadAborters.get(localId)?.abort()
  removeTaskInternal(localId)
  bumpList()
}

export function clearFinishedUploads() {
  const kept = []
  for (const item of [...uploadTaskState.tasks]) {
    const view = deriveUploadTaskView(item)
    const finished = item.stage === 'accepted'
      && item.searchable !== null && item.searchable !== undefined
      && ['ready', 'completed-empty', 'failed', 'cancelled'].includes(view.key)
    if (finished) {
      localFiles.delete(item.localId)
      uploadAborters.delete(item.localId)
    } else {
      kept.push(item)
    }
  }
  uploadTaskState.tasks.splice(0, uploadTaskState.tasks.length, ...kept)
  if (!uploadTaskState.tasks.length) uploadTaskState.panelOpen = false
  persist()
  bumpList()
}

/** 退出或切换账号：清理界面状态与持久化的跟踪标识，并中止进行中的传输。 */
export function resetUploadTasks() {
  initInflight = null
  initInflightUid = ''
  stopPolling()
  for (const controller of uploadAborters.values()) {
    try { controller.abort() } catch { /* ignore */ }
  }
  uploadAborters.clear()
  localFiles.clear()
  uploadTaskState.ownerId = ''
  uploadTaskState.ready = false
  uploadTaskState.panelOpen = false
  uploadTaskState.tasks.splice(0, uploadTaskState.tasks.length)
  storageRemove()
}

let initInflight = null
let initInflightUid = ''

/** 同账号刷新后恢复已受理任务：先校验知识库权限，再向服务端读取名称与状态。 */
export function initUploadTasks(ownerId) {
  const uid = ownerId || ''
  if (!uid) {
    resetUploadTasks()
    return Promise.resolve()
  }
  if (uploadTaskState.ownerId === uid && uploadTaskState.ready) {
    ensurePolling()
    return Promise.resolve()
  }
  if (initInflight && initInflightUid === uid) return initInflight
  initInflightUid = uid
  initInflight = runInitUploadTasks(uid).finally(() => {
    if (initInflightUid === uid) {
      initInflight = null
      initInflightUid = ''
    }
  })
  return initInflight
}

async function runInitUploadTasks(uid) {
  if (uploadTaskState.ownerId && uploadTaskState.ownerId !== uid) resetUploadTasks()

  uploadTaskState.ownerId = uid
  uploadTaskState.ready = false
  stopPolling()
  for (const controller of uploadAborters.values()) {
    try { controller.abort() } catch { /* ignore */ }
  }
  uploadAborters.clear()
  localFiles.clear()
  uploadTaskState.tasks.splice(0, uploadTaskState.tasks.length)

  const stored = parseTrackStore(storageGet())
  if (!stored || stored.ownerId !== uid || !stored.items.length) {
    if (stored && stored.ownerId !== uid) storageRemove()
    uploadTaskState.ready = true
    return
  }

  const restored = stored.items.map((record) => ({
    localId: nextLocalId(),
    kbId: record.kbId,
    kbName: '',
    fileName: '',
    title: '',
    stage: 'accepted',
    documentId: record.documentId,
    taskId: record.taskId || null,
    serverStatus: null,
    searchable: null,
    restoring: true,
    statusError: ''
  }))
  uploadTaskState.tasks.push(...restored)
  uploadTaskState.panelOpen = true

  let catalog = null
  try {
    catalog = await listKnowledgeBases()
  } catch {
    catalog = null
  }
  if (uploadTaskState.ownerId !== uid) return

  if (catalog) {
    const byId = new Map((Array.isArray(catalog) ? catalog : []).map((kb) => [kb.id, kb]))
    for (const item of [...uploadTaskState.tasks]) {
      const kb = byId.get(item.kbId)
      if (!kb) {
        // 恢复时重新校验权限：不再可见的私有库不展示其任务详情。
        removeTaskInternal(item.localId, { skipPersist: true })
        continue
      }
      item.kbName = kb.name || ''
    }
  } else {
    for (const item of uploadTaskState.tasks) {
      item.kbName = '知识库'
      item.statusError = '恢复任务时无法确认知识库权限，请稍后刷新'
    }
  }

  const pending = uploadTaskState.tasks.filter((item) => item.stage === 'accepted')
  for (let index = 0; index < pending.length; index += 3) {
    await Promise.all(pending.slice(index, index + 3).map((item) => refreshTask(item)))
    if (uploadTaskState.ownerId !== uid) return
  }
  if (uploadTaskState.ownerId !== uid) return

  uploadTaskState.ready = true
  persist()
  bumpList()
  ensurePolling()
}

export function syncUploadTasksAccount(ownerId) {
  if (!ownerId) {
    resetUploadTasks()
    return Promise.resolve()
  }
  return initUploadTasks(ownerId)
}
