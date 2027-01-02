import axios from 'axios'
import { normalizeKbIds, kbIdsQueryValue, readScopeConfirmRequired, writeScopeConfirmRequired } from '../utils/kbWorkbench.js'

// 根据环境变量设置 API 基础 URL
const API_BASE_URL =
  import.meta.env.VITE_API_BASE_URL ||
  (process.env.NODE_ENV === 'production'
    ? '/api' // 生产环境使用相对路径
    : `${window.location.protocol}//${window.location.hostname}:8123/api`) // 开发环境使用当前访问IP

// 创建axios实例
const request = axios.create({
  baseURL: API_BASE_URL,
  timeout: 60000,
  withCredentials: true
})

// 封装SSE连接
export const connectSSE = (url, params, onMessage, onError) => {
  // 构建带参数的URL
  const queryString = Object.keys(params)
    .map(
      (key) => `${encodeURIComponent(key)}=${encodeURIComponent(params[key])}`
    )
    .join('&')

  const fullUrl = `${API_BASE_URL}${url}?${queryString}`

  // 创建EventSource
  const eventSource = new EventSource(fullUrl, { withCredentials: true })

  eventSource.onmessage = (event) => {
    let data = event.data

    // 检查是否是特殊标记
    if (data === '[DONE]') {
      if (onMessage) onMessage('[DONE]')
    } else {
      // 处理普通消息
      if (onMessage) onMessage(data)
    }
  }

  eventSource.onerror = (error) => {
    if (onError) onError(error)
    eventSource.close()
  }

  // 返回eventSource实例，以便后续可以关闭连接
  return eventSource
}

// 获取或生成会话级 chatId（存 sessionStorage，关闭标签页自动清除）
export const getPersistentChatId = () => {
  let chatId = sessionStorage.getItem('chatId')
  if (!chatId) {
    chatId = crypto.randomUUID
      ? crypto.randomUUID()
      : 'chat_' + Math.random().toString(36).substring(2, 18)
    sessionStorage.setItem('chatId', chatId)
  }
  return chatId
}

// 问答使用的知识库范围：未选择时不传 kbIds，由后端默认检索公开政策库
const SELECTED_KB_STORAGE_KEY = 'policy_selected_kb_ids'
export const KB_SCOPE_CHANGE_EVENT = 'policy-kb-scope-changed'
export const getSelectedKbIds = () => {
  try {
    const value = JSON.parse(localStorage.getItem(SELECTED_KB_STORAGE_KEY) || '[]')
    return normalizeKbIds(value)
  } catch {
    return []
  }
}
const persistSelectedKbIds = (clean) => {
  if (clean.length) localStorage.setItem(SELECTED_KB_STORAGE_KEY, JSON.stringify(clean))
  else localStorage.removeItem(SELECTED_KB_STORAGE_KEY)
}
const dispatchKbScopeChange = (clean) => {
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent(KB_SCOPE_CHANGE_EVENT, { detail: clean }))
  }
}
export const isKbScopeConfirmationRequired = () => readScopeConfirmRequired(window.localStorage)
// 用户主动选择/确认范围：更新范围并清除“待确认新范围”标记。
export const setSelectedKbIds = (ids) => {
  const clean = normalizeKbIds(Array.isArray(ids) ? ids : [])
  persistSelectedKbIds(clean)
  writeScopeConfirmRequired(window.localStorage, false)
  dispatchKbScopeChange(clean)
  return clean
}
// 权限失效导致自动移出范围时保留待确认标记，避免空选择被静默当成默认公开库。
export const replaceSelectedKbIdsAfterInvalidation = (ids, removedCount = 0) => {
  const clean = normalizeKbIds(Array.isArray(ids) ? ids : [])
  persistSelectedKbIds(clean)
  if (removedCount > 0) writeScopeConfirmRequired(window.localStorage, true)
  dispatchKbScopeChange(clean)
  return clean
}

// 显式传入 kbIds 时以请求捕获的范围为准，保证页面展示与请求范围一致。
const resolveKbIdsForRequest = (kbIds) => kbIdsQueryValue(Array.isArray(kbIds) ? kbIds : getSelectedKbIds())

// 政策问答 SSE 流式对话
export const chatWithPolicyApp = (message, chatId, model, enableWebSearch = false, kbIds = undefined) => {
  const params = { message, chatId, enableWebSearch }
  if (model) params.model = model
  const kbValue = resolveKbIdsForRequest(kbIds)
  if (kbValue) params.kbIds = kbValue
  return connectSSE('/ai/policy_app/chat/sse', params)
}

// 信息采集研究员 Agent SSE 流式
export const chatWithResearchAgent = (message, model, conversationId, enableWebSearch = false, kbIds = undefined) => {
  let chatId = conversationId || sessionStorage.getItem('researchChatId')
  if (!chatId) {
    chatId = crypto.randomUUID()
    sessionStorage.setItem('researchChatId', chatId)
  }
  const params = { message, chatId, enableWebSearch }
  if (model) params.model = model
  const kbValue = resolveKbIdsForRequest(kbIds)
  if (kbValue) params.kbIds = kbValue
  return connectSSE('/ai/research/chat', params)
}

// 公文写作模式（基于写作 Skill）
export const chatWithWriting = (message, model, conversationId, writingType) => {
  let chatId = conversationId || sessionStorage.getItem('writingChatId')
  if (!chatId) {
    chatId = crypto.randomUUID()
    sessionStorage.setItem('writingChatId', chatId)
  }
  const params = { message, chatId }
  if (model) params.model = model
  if (writingType) params.writingType = writingType
  return connectSSE('/ai/writing/chat/sse', params)
}

// 账号登录（HttpOnly 会话 Cookie，由浏览器自动携带）
export const getCurrentUser = () =>
  request.get('/ai/auth/me').then((r) => r.data)
const csrfHeaders = { 'X-Policy-Request': '1' }
export const loginAccount = (username, password) =>
  request
    .post('/ai/auth/login', { username, password }, { headers: csrfHeaders })
    .then((r) => r.data)
export const registerAccount = (username, password) =>
  request
    .post('/ai/auth/register', { username, password }, { headers: csrfHeaders })
    .then((r) => r.data)
export const logoutAccount = () =>
  request.post('/ai/auth/logout', null, { headers: csrfHeaders }).then((r) => r.data)

// 可选模型清单（后端配置驱动）
export const getAvailableModels = () =>
  request.get('/ai/models').then((r) => r.data)

// 写作类型清单（按文种/场景）
export const getWritingTypes = () =>
  request.get('/ai/writing/types').then((r) => r.data)

// 账号会话历史 / 收藏 / 反馈（写接口携带 CSRF 确认头）
export const getConversations = () =>
  request.get('/ai/conversations').then((r) => r.data)
export const getConversation = (id) =>
  request.get(`/ai/conversations/${encodeURIComponent(id)}`).then((r) => r.data)
export const renameConversation = (id, title) =>
  request
    .patch(`/ai/conversations/${encodeURIComponent(id)}`, { title }, { headers: csrfHeaders })
    .then((r) => r.data)
export const deleteConversation = (id) =>
  request
    .delete(`/ai/conversations/${encodeURIComponent(id)}`, { headers: csrfHeaders })
    .then((r) => r.data)
export const getFavorites = () =>
  request.get('/ai/favorites').then((r) => r.data)
export const getFavorite = (id) =>
  request.get(`/ai/favorites/${encodeURIComponent(id)}`).then((r) => r.data)
export const createFavorite = (conversationId, messageIds, title) =>
  request
    .post('/ai/favorites', { conversationId, messageIds, title }, { headers: csrfHeaders })
    .then((r) => r.data)
export const renameFavorite = (id, title) =>
  request
    .patch(`/ai/favorites/${encodeURIComponent(id)}`, { title }, { headers: csrfHeaders })
    .then((r) => r.data)
export const removeFavorite = (id) =>
  request
    .delete(`/ai/favorites/${encodeURIComponent(id)}`, { headers: csrfHeaders })
    .then((r) => r.data)
export const batchDeleteFavorites = (ids) =>
  request
    .post('/ai/favorites/batch-delete', { ids }, { headers: csrfHeaders })
    .then((r) => r.data)
export const getFeedbacks = () =>
  request.get('/ai/feedback').then((r) => r.data)
export const submitFeedback = (messageId, rating, comment) =>
  request
    .post('/ai/feedback', { messageId, rating, comment }, { headers: csrfHeaders })
    .then((r) => r.data)

// 知识库管理（P0）：列表/创建/更新/删除与成员管理
export const listKnowledgeBases = () =>
  request.get('/ai/kbs').then((r) => r.data)
export const createKnowledgeBase = (payload) =>
  request.post('/ai/kbs', payload, { headers: csrfHeaders }).then((r) => r.data)
export const updateKnowledgeBase = (id, payload) =>
  request.patch(`/ai/kbs/${encodeURIComponent(id)}`, payload, { headers: csrfHeaders }).then((r) => r.data)
export const deleteKnowledgeBase = (id) =>
  request.delete(`/ai/kbs/${encodeURIComponent(id)}`, { headers: csrfHeaders }).then((r) => r.data)
export const listKnowledgeBaseDocuments = (id, params = {}) =>
  request.get(`/ai/kbs/${encodeURIComponent(id)}/documents`, { params }).then((r) => r.data)
export const uploadKnowledgeDocument = (id, file, title, options = {}) => {
  const form = new FormData()
  form.append('file', file)
  if (title) form.append('title', title)
  return request
    .post(`/ai/kbs/${encodeURIComponent(id)}/documents`, form, {
      headers: { 'X-Policy-Request': '1' },
      timeout: 180000,
      signal: options.signal,
      onUploadProgress: options.onUploadProgress
    })
    .then((r) => r.data)
}
export const getEvaluationDatasets = () =>
  request.get('/ai/evaluation/datasets').then((r) => r.data)
export const listEvaluations = (kbId) =>
  request.get(`/ai/kbs/${encodeURIComponent(kbId)}/evaluations`).then((r) => r.data)
export const startEvaluation = (kbId, payload) =>
  request.post(`/ai/kbs/${encodeURIComponent(kbId)}/evaluations`, payload, { headers: csrfHeaders, timeout: 30000 }).then((r) => r.data)
export const getEvaluation = (kbId, runId) =>
  request.get(`/ai/kbs/${encodeURIComponent(kbId)}/evaluations/${encodeURIComponent(runId)}`).then((r) => r.data)
export const getKbMetrics = (kbId, limit = 30) =>
  request.get(`/ai/kbs/${encodeURIComponent(kbId)}/metrics`, { params: { limit } }).then((r) => r.data)
export const getKnowledgeDocument = (kbId, documentId) =>
  request.get(`/ai/kbs/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(documentId)}`).then((r) => r.data)
export const listDocumentChunks = (kbId, documentId, params = {}) =>
  request.get(`/ai/kbs/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(documentId)}/chunks`, { params }).then((r) => r.data)
export const updateDocumentChunk = (kbId, documentId, chunkId, payload) =>
  request.put(`/ai/kbs/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(documentId)}/chunks/${encodeURIComponent(chunkId)}`, payload, { headers: csrfHeaders }).then((r) => r.data)
export const listChunkRevisions = (kbId, documentId, chunkId) =>
  request.get(`/ai/kbs/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(documentId)}/chunks/${encodeURIComponent(chunkId)}/revisions`).then((r) => r.data)
export const revertDocumentChunk = (kbId, documentId, chunkId, payload) =>
  request.post(`/ai/kbs/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(documentId)}/chunks/${encodeURIComponent(chunkId)}/revert`, payload, { headers: csrfHeaders }).then((r) => r.data)
export const reparseKnowledgeDocument = (id, documentId) =>
  request.post(`/ai/kbs/${encodeURIComponent(id)}/documents/${encodeURIComponent(documentId)}/reparse`, null, { headers: csrfHeaders }).then((r) => r.data)
export const cancelKnowledgeDocument = (id, documentId) =>
  request.post(`/ai/kbs/${encodeURIComponent(id)}/documents/${encodeURIComponent(documentId)}/cancel`, null, { headers: csrfHeaders }).then((r) => r.data)
export const deleteKnowledgeDocument = (id, documentId) =>
  request.delete(`/ai/kbs/${encodeURIComponent(id)}/documents/${encodeURIComponent(documentId)}`, { headers: csrfHeaders }).then((r) => r.data)
export const batchKnowledgeDocuments = (id, action, documentIds) =>
  request.post(`/ai/kbs/${encodeURIComponent(id)}/documents/batch`, { action, documentIds }, { headers: csrfHeaders }).then((r) => r.data)
export const listKbMembers = (id) =>
  request.get(`/ai/kbs/${encodeURIComponent(id)}/members`).then((r) => r.data)
export const addKbMember = (id, payload) =>
  request.post(`/ai/kbs/${encodeURIComponent(id)}/members`, payload, { headers: csrfHeaders }).then((r) => r.data)
export const updateKbMember = (id, userId, payload) =>
  request.put(`/ai/kbs/${encodeURIComponent(id)}/members/${encodeURIComponent(userId)}`, payload, { headers: csrfHeaders }).then((r) => r.data)
export const removeKbMember = (id, userId) =>
  request.delete(`/ai/kbs/${encodeURIComponent(id)}/members/${encodeURIComponent(userId)}`, { headers: csrfHeaders }).then((r) => r.data)

// 基于当前 API 基地址拼接后端资源地址（头像、管理后台对象下载等）
export const apiUrl = (path) => {
  if (!path) return ''
  if (/^https?:\/\//i.test(path)) return path
  return `${API_BASE_URL}${path.startsWith('/') ? path : `/${path}`}`
}

// 个人资料与头像
export const getProfile = () =>
  request.get('/ai/profile').then((r) => r.data)
export const updateProfile = (payload) =>
  request.patch('/ai/profile', payload, { headers: csrfHeaders }).then((r) => r.data)
export const changePassword = (currentPassword, newPassword) =>
  request
    .post('/ai/profile/password', { currentPassword, newPassword }, { headers: csrfHeaders })
    .then((r) => r.data)
export const uploadAvatar = (file) => {
  const form = new FormData()
  form.append('file', file)
  return request
    .post('/ai/profile/avatar', form, { headers: csrfHeaders })
    .then((r) => r.data)
}

// 引用原文预览（公开只读）：返回文档段落块与片段编号，用于定位并高亮引用段落
export const getDocumentPreview = (versionId) =>
  request
    .get(`/ai/documents/${encodeURIComponent(versionId)}/preview`)
    .then((r) => r.data)

// 管理后台（仅管理员）
export const getAdminOverview = () =>
  request.get('/ai/admin/overview').then((r) => r.data)
// 入库快照（分页 + 单条详情，替代全量 overview）
export const getAdminSnapshotSummary = () =>
  request.get('/ai/admin/snapshots/summary').then((r) => r.data)
export const getAdminSnapshots = (params = {}) =>
  request.get('/ai/admin/snapshots', { params }).then((r) => r.data)
export const getAdminSnapshotDetail = (id) =>
  request.get(`/ai/admin/snapshots/${encodeURIComponent(id)}`).then((r) => r.data)
// 对象存储（汇总 + 分页对象查询，替代全量对象列表）
export const getAdminStorageSummary = () =>
  request.get('/ai/admin/storage/summary').then((r) => r.data)
export const getAdminStorageObjects = (params = {}) =>
  request.get('/ai/admin/storage/objects', { params }).then((r) => r.data)
// 附件解析管理（独立附件解析服务监控）
export const getAdminAttachmentSummary = (params = {}) =>
  request.get('/ai/admin/attachments/summary', { params }).then((r) => r.data)
export const getAdminAttachments = (params = {}) =>
  request.get('/ai/admin/attachments', { params }).then((r) => r.data)
// 站点语料处理管道（下载/解析/向量）
export const getAdminSitePipeline = (siteCode) =>
  request.get(`/ai/admin/sources/${encodeURIComponent(siteCode)}/pipeline`).then((r) => r.data)
export const startAdminParse = (siteCode, batchId) =>
  request
    .post(
      `/ai/admin/sources/${encodeURIComponent(siteCode)}/parse`,
      batchId ? { batchId } : {},
      { headers: { 'X-Policy-Request': '1' } }
    )
    .then((r) => r.data)
export const startAdminVectorIndex = (siteCode, batchId) =>
  request
    .post(
      `/ai/admin/sources/${encodeURIComponent(siteCode)}/vector-index`,
      batchId ? { batchId } : {},
      { headers: { 'X-Policy-Request': '1' } }
    )
    .then((r) => r.data)
export const stopAdminPipelineJob = (jobId) =>
  request
    .post(
      `/ai/admin/pipeline/jobs/${encodeURIComponent(jobId)}/stop`,
      {},
      { headers: { 'X-Policy-Request': '1' } }
    )
    .then((r) => r.data)
export const getAdminDashboard = (days = 7) =>
  request.get('/ai/admin/dashboard', { params: { days } }).then((r) => r.data)
export const getAdminDocuments = () =>
  request.get('/ai/admin/documents').then((r) => r.data)
export const getAdminSources = () =>
  request.get('/ai/admin/sources').then((r) => r.data)
export const getAdminSourceBatches = (siteCode, params) =>
  request.get(`/ai/admin/sources/${encodeURIComponent(siteCode)}/batches`, { params }).then((r) => r.data)
export const getAdminSourceBatch = (siteCode, id) =>
  request.get(`/ai/admin/sources/${encodeURIComponent(siteCode)}/batches/${encodeURIComponent(id)}`).then((r) => r.data)
export const getAdminDocumentChunks = (versionId) =>
  request
    .get(`/ai/admin/documents/${encodeURIComponent(versionId)}/chunks`)
    .then((r) => r.data)
export const getAdminUsers = () =>
  request.get('/ai/admin/users').then((r) => r.data)
export const getAdminAuthEvents = (limit = 100) =>
  request.get('/ai/admin/auth-events', { params: { limit } }).then((r) => r.data)
export const getAdminRuns = () =>
  request.get('/ai/admin/runs').then((r) => r.data)
export const getAdminPolicyUpdates = () =>
  request.get('/ai/admin/policy-updates').then((r) => r.data)
export const getAdminSourceOverview = (siteCode, params) =>
  request.get(`/ai/admin/sources/${encodeURIComponent(siteCode)}/overview`, { params }).then((r) => r.data)
export const startAdminRun = (payload) =>
  request.post('/ai/admin/runs', payload).then((r) => r.data)
export const stopAdminRun = (id) =>
  request.post(`/ai/admin/runs/${encodeURIComponent(id)}/stop`).then((r) => r.data)
export const resumeAdminRun = (id) =>
  request.post(`/ai/admin/runs/${encodeURIComponent(id)}/resume`).then((r) => r.data)
export const getAdminGuides = (params) =>
  request.get('/ai/admin/guides', { params }).then((r) => r.data)
export const getAdminGuide = (id) =>
  request.get(`/ai/admin/guides/${encodeURIComponent(id)}`).then((r) => r.data)
export const getAdminErrors = (params) =>
  request.get('/ai/admin/errors', { params }).then((r) => r.data)
export const getAdminSchedule = () =>
  request.get('/ai/admin/schedule').then((r) => r.data)
export const updateAdminSchedule = (payload) =>
  request.put('/ai/admin/schedule', payload).then((r) => r.data)
export const triggerAdminVector = (siteCode, id) =>
  request
    .post(`/ai/admin/sources/${encodeURIComponent(siteCode)}/batches/${encodeURIComponent(id)}/vector-trigger`)
    .then((r) => r.data)

export default {
  chatWithPolicyApp,
  chatWithResearchAgent,
  chatWithWriting,
  getPersistentChatId,
  getSelectedKbIds,
  setSelectedKbIds,
  replaceSelectedKbIdsAfterInvalidation,
  isKbScopeConfirmationRequired,
  listKnowledgeBases,
  createKnowledgeBase,
  updateKnowledgeBase,
  deleteKnowledgeBase,
  listKnowledgeBaseDocuments,
  uploadKnowledgeDocument,
  getEvaluationDatasets,
  listEvaluations,
  startEvaluation,
  getEvaluation,
  getKbMetrics,
  getKnowledgeDocument,
  listDocumentChunks,
  updateDocumentChunk,
  listChunkRevisions,
  revertDocumentChunk,
  reparseKnowledgeDocument,
  cancelKnowledgeDocument,
  deleteKnowledgeDocument,
  batchKnowledgeDocuments,
  listKbMembers,
  addKbMember,
  updateKbMember,
  removeKbMember,
  getCurrentUser,
  loginAccount,
  registerAccount,
  logoutAccount,
  getAvailableModels,
  getWritingTypes,
  getConversations,
  getConversation,
  renameConversation,
  deleteConversation,
  getFavorites,
  getFavorite,
  createFavorite,
  renameFavorite,
  removeFavorite,
  batchDeleteFavorites,
  getFeedbacks,
  submitFeedback,
  apiUrl,
  getProfile,
  updateProfile,
  changePassword,
  uploadAvatar,
  getDocumentPreview,
  getAdminOverview
}
