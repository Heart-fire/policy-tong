import request from '@/utils/http'

/** 管理后台概览：统计、流量趋势、反馈与 AI 运行表现 */
export function fetchAdminDashboard(days = 7) {
  return request.get<any>({ url: '/api/ai/admin/dashboard', params: { days } })
}

/** 知识库容量：文档/片段/向量/附件计数 + PostgreSQL 表占用 + MinIO 对象占用 */
export function fetchAdminCapacity() {
  return request.get<any>({ url: '/api/ai/admin/capacity' })
}

/** 站点列表（经主应用代理抓取服务） */
export function fetchAdminSources() {
  return request.get<any[]>({ url: '/api/ai/admin/sources' })
}

/** 新增 / 编辑站点 */
export function createAdminSource(payload: any) {
  return request.post<any>({ url: '/api/ai/admin/sources', data: payload })
}
export function updateAdminSource(siteCode: string, payload: any) {
  return request.put<any>({ url: `/api/ai/admin/sources/${encodeURIComponent(siteCode)}`, data: payload })
}

/** 站点语料管道汇总：下载/解析/向量计数、后台任务、抓取批次 */
export function fetchSitePipeline(siteCode: string) {
  return request.get<any>({
    url: `/api/ai/admin/sources/${encodeURIComponent(siteCode)}/pipeline`
  })
}

/** 站点抓取批次列表 */
export function fetchSourceBatches(siteCode: string, params: { limit?: number; offset?: number } = {}) {
  return request.get<any>({
    url: `/api/ai/admin/sources/${encodeURIComponent(siteCode)}/batches`,
    params
  })
}

export function fetchBatchPipeline(siteCode: string, runId: number) {
  return request.get<any>({
    url: `/api/ai/admin/sources/${encodeURIComponent(siteCode)}/batches/${runId}/pipeline`,
    showErrorMessage: false
  })
}

export function startBatchStage(siteCode: string, runId: number, stage: 'parse' | 'vector-index') {
  return request.post<any>({
    url: `/api/ai/admin/sources/${encodeURIComponent(siteCode)}/batches/${runId}/${stage}`,
    data: {}
  })
}

export interface CaptureGuideRow {
  id: number
  title: string
  documentNo?: string
  publishTime?: string
  changeType?: string
}

export interface CaptureAttachment {
  attachmentId: string
  anchorText?: string
  originalUrl?: string
  finalUrl?: string
  placeholder?: string
  contentType?: string
  relationHint?: string
  rawKey?: string
  sizeBytes?: number
  downloadStatus?: string
  errorMessage?: string
}

interface CaptureAttachmentLink {
  attachment_id: string
  anchor_text?: string
  url?: string
  final_url?: string
  placeholder?: string
  content_type?: string
  relation_hint?: string
  raw_path?: string
  raw_bytes?: number
  download_status?: string
  error_message?: string
}

export interface CaptureGuideDetail extends CaptureGuideRow {
  runId: number
  siteCode: string
  url?: string
  markdown?: string
  markdownKey?: string
  markdownError?: string
  normalizedHtmlKey?: string
  rawPageKey?: string
  attachments?: CaptureAttachment[]
  attachmentInfo?: CaptureAttachmentLink[]
}

export type CaptureChangeType = 'NEW' | 'CHANGED' | 'UNCHANGED'

export function fetchBatchGuides(
  params: { site: string; runId: number; limit: number; offset: number; keyword?: string; changeType?: CaptureChangeType },
  signal?: AbortSignal
) {
  return request.get<{ items: CaptureGuideRow[]; total: number }>({
    url: '/api/ai/admin/guides',
    params,
    signal,
    showErrorMessage: false
  })
}

export function fetchCaptureGuide(id: number, signal?: AbortSignal) {
  return request.get<CaptureGuideDetail>({
    url: `/api/ai/admin/guides/${id}`,
    signal,
    showErrorMessage: false
  })
}

/** 站点概览（含政策台账） */
export function fetchSourceOverview(
  siteCode: string,
  params: { policyLimit?: number; policyOffset?: number } = {}
) {
  return request.get<any>({
    url: `/api/ai/admin/sources/${encodeURIComponent(siteCode)}/overview`,
    params
  })
}

/** 开始抓取（下载） */
export function startCrawl(payload: { siteCode: string; limit: number; batchId: string; triggerType?: string }) {
  return request.post<any>({ url: '/api/ai/admin/runs', data: payload })
}

export function stopCrawl(runId: number) {
  return request.post<any>({ url: `/api/ai/admin/runs/${runId}/stop`, data: {} })
}

export function resumeCrawl(runId: number) {
  return request.post<any>({ url: `/api/ai/admin/runs/${runId}/resume`, data: {} })
}

/** 开始解析（下载完成后手动触发；解析完成后自动链式向量导入） */
export function startParse(siteCode: string, batchId?: string) {
  return request.post<any>({
    url: `/api/ai/admin/sources/${encodeURIComponent(siteCode)}/parse`,
    data: batchId ? { batchId } : {}
  })
}

/** 单独开始向量导入（只处理已解析未索引的文档与附件） */
export function startVectorIndex(siteCode: string, batchId?: string) {
  return request.post<any>({
    url: `/api/ai/admin/sources/${encodeURIComponent(siteCode)}/vector-index`,
    data: batchId ? { batchId } : {}
  })
}

/** 停止解析/向量后台任务 */
export function stopPipelineJob(jobId: string) {
  return request.post<any>({
    url: `/api/ai/admin/pipeline/jobs/${encodeURIComponent(jobId)}/stop`,
    data: {}
  })
}

/** 知识库文档列表 */
export function fetchAdminDocuments() {
  return request.get<any>({ url: '/api/ai/admin/documents' })
}

/** 文档片段下钻 */
export function fetchAdminDocumentChunks(versionId: string) {
  return request.get<any>({
    url: `/api/ai/admin/documents/${encodeURIComponent(versionId)}/chunks`
  })
}

/** 附件解析管理（支持按站点筛选） */
export function fetchAdminAttachments(params: any = {}) {
  return request.get<any>({ url: '/api/ai/admin/attachments', params })
}
export function fetchAdminAttachmentSummary(params: any = {}) {
  return request.get<any>({ url: '/api/ai/admin/attachments/summary', params })
}

/** 入库快照（分页 + 单条详情） */
export function fetchAdminSnapshotSummary() {
  return request.get<any>({ url: '/api/ai/admin/snapshots/summary' })
}
export function fetchAdminSnapshots(params: any = {}) {
  return request.get<any>({ url: '/api/ai/admin/snapshots', params })
}
export function fetchAdminSnapshotDetail(id: string) {
  return request.get<any>({ url: `/api/ai/admin/snapshots/${encodeURIComponent(id)}` })
}

/** 对象存储（汇总 + 分页对象） */
export function fetchAdminStorageSummary() {
  return request.get<any>({ url: '/api/ai/admin/storage/summary' })
}
export function fetchAdminStorageObjects(params: any = {}) {
  return request.get<any>({ url: '/api/ai/admin/storage/objects', params })
}

/** 政策更新 / 用户审计 / 运行与模型 / 调度 */
export function fetchAdminPolicyUpdates() {
  return request.get<any>({ url: '/api/ai/admin/policy-updates' })
}
export function fetchAdminUsers() {
  return request.get<any>({ url: '/api/ai/admin/users' })
}
export function fetchAdminAuthEvents(limit = 100) {
  return request.get<any>({ url: '/api/ai/admin/auth-events', params: { limit } })
}
export function fetchAdminRuns() {
  return request.get<any>({ url: '/api/ai/admin/runs' })
}
export function fetchAdminSchedule() {
  return request.get<any>({ url: '/api/ai/admin/schedule' })
}
export function updateAdminSchedule(payload: any) {
  return request.put<any>({ url: '/api/ai/admin/schedule', data: payload })
}

/** 外部 MCP 服务管理：连接配置、工具目录同步、工具启停/审批与调用审计 */
export function fetchMcpServices() {
  return request.get<any[]>({ url: '/api/ai/admin/mcp-services' })
}

export function createMcpService(payload: any) {
  return request.post<any>({ url: '/api/ai/admin/mcp-services', data: payload })
}

export function updateMcpService(id: string, payload: any) {
  return request.put<any>({ url: `/api/ai/admin/mcp-services/${id}`, data: payload })
}

export function deleteMcpService(id: string) {
  return request.del<any>({ url: `/api/ai/admin/mcp-services/${id}` })
}

export function testMcpService(id: string) {
  return request.post<any>({ url: `/api/ai/admin/mcp-services/${id}/test`, data: {} })
}

export function refreshMcpService(id: string) {
  return request.post<any>({ url: `/api/ai/admin/mcp-services/${id}/refresh`, data: {} })
}

export function updateMcpUsage(id: string, usageInstructions: string) {
  return request.put<any>({ url: `/api/ai/admin/mcp-services/${id}/usage`, data: { usageInstructions } })
}

export function updateMcpToolSetting(
  id: string,
  payload: { toolName: string; enabled?: boolean; requireApproval?: boolean }
) {
  return request.put<any>({ url: `/api/ai/admin/mcp-services/${id}/tools/settings`, data: payload })
}

export function fetchMcpCallLogs(id?: string, limit = 50) {
  return request.get<any>({
    url: id ? `/api/ai/admin/mcp-services/${id}/call-logs` : '/api/ai/admin/mcp-services/call-logs',
    params: { limit }
  })
}
