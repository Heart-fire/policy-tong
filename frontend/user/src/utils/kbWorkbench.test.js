import test from 'node:test'
import assert from 'node:assert/strict'
import {
  uploadFileProblem,
  groupKnowledgeBases,
  normalizeKbIds,
  kbIdsQueryValue,
  findInvalidKbIds,
  hasPublishedIndex,
  docListIndexView,
  docDetailIndexView,
  deriveUploadTaskView,
  needsStatusPolling,
  serializeTrackStore,
  parseTrackStore,
  KB_SCOPE_CONFIRM_STORAGE_KEY,
  readScopeConfirmRequired,
  writeScopeConfirmRequired
} from './kbWorkbench.js'

const file = (name, size) => ({ name, size })

test('上传文件校验逐个反馈格式、大小与空文件', () => {
  assert.equal(uploadFileProblem(file('a.md', 10)), '')
  assert.match(uploadFileProblem(file('a.exe', 10)), /仅支持/)
  assert.match(uploadFileProblem(file('a.pdf', 20 * 1024 * 1024 + 1)), /20MB/)
  assert.match(uploadFileProblem(file('a.txt', 0)), /为空/)
})

test('知识库按公开与私有分组，保持原顺序', () => {
  const { publicKbs, privateKbs } = groupKnowledgeBases([
    { id: 'p1', visibility: 'PUBLIC' },
    { id: 'a', visibility: 'PRIVATE' },
    { id: 'p2', visibility: 'PUBLIC' },
    { id: 'b', visibility: 'PRIVATE' }
  ])
  assert.deepEqual(publicKbs.map((k) => k.id), ['p1', 'p2'])
  assert.deepEqual(privateKbs.map((k) => k.id), ['a', 'b'])
})

test('检索范围去重并限制 10 个，空数组不发送 kbIds', () => {
  assert.deepEqual(normalizeKbIds([' a ', 'b', 'a', '', null]), ['a', 'b'])
  assert.equal(kbIdsQueryValue([]), '')
  assert.equal(kbIdsQueryValue(['a', 'b']), 'a,b')
  assert.equal(normalizeKbIds(Array.from({ length: 12 }, (_, i) => `kb${i}`)).length, 10)
})

test('显式选择的知识库不在可见列表时判定失效', () => {
  const visible = [{ id: 'pub' }, { id: 'a' }]
  assert.deepEqual(findInvalidKbIds(['a', 'revoked'], visible), ['revoked'])
  assert.deepEqual(findInvalidKbIds([], visible), [])
})

test('自动移除失效范围后保留待确认标记，只有显式确认/调整才清除', () => {
  const store = new Map()
  const storage = {
    getItem: (key) => (store.has(key) ? store.get(key) : null),
    setItem: (key, value) => store.set(key, value),
    removeItem: (key) => store.delete(key)
  }
  assert.equal(readScopeConfirmRequired(storage), false)
  writeScopeConfirmRequired(storage, true)
  assert.equal(store.get(KB_SCOPE_CONFIRM_STORAGE_KEY), '1')
  assert.equal(readScopeConfirmRequired(storage), true)
  writeScopeConfirmRequired(storage, false)
  assert.equal(readScopeConfirmRequired(storage), false)
  assert.equal(store.has(KB_SCOPE_CONFIRM_STORAGE_KEY), false)
  // 存储异常不抛出
  const broken = { getItem() { throw new Error('denied') }, setItem() { throw new Error('denied') }, removeItem() { throw new Error('denied') } }
  assert.equal(readScopeConfirmRequired(broken), false)
  assert.doesNotThrow(() => writeScopeConfirmRequired(broken, true))
})

test('可检索必须同时有发布版本与启用分块', () => {
  assert.equal(hasPublishedIndex({ versionId: 'v1', enabledChunkCount: 2 }), true)
  assert.equal(hasPublishedIndex({ versionId: 'v1', enabledChunkCount: 0 }), false)
  assert.equal(hasPublishedIndex({ versionId: null, enabledChunkCount: 3 }), false)
})

test('列表索引状态：首次上传失败/待处理不显示可检索，重解析时旧版本可检索', () => {
  assert.equal(docListIndexView({ status: 'FAILED', versionId: null, chunks: 0 }).label, '失败')
  assert.equal(docListIndexView({ status: 'PENDING', versionId: null, chunks: 0 }).label, '待处理')
  assert.equal(docListIndexView({ status: 'COMPLETED', versionId: 'v1', chunks: 5 }).label, '可检索')
  assert.equal(docListIndexView({ status: 'COMPLETED', versionId: null, chunks: 0 }).key, 'completed-empty')
  const reparse = docListIndexView({ status: 'PROCESSING', versionId: 'v1', chunks: 5 })
  assert.equal(reparse.label, '旧版本可检索 · 重新解析中')
  assert.equal(reparse.oldVersionSearchable, true)
  assert.equal(docListIndexView({ status: 'FAILED', versionId: 'v1', chunks: 5 }).oldVersionSearchable, true)
})

test('详情索引状态使用启用分块数，全部禁用时不显示可检索', () => {
  assert.equal(docDetailIndexView({ status: 'COMPLETED', versionId: 'v1', chunkCount: 5, enabledChunkCount: 0 }).key, 'completed-empty')
  assert.equal(docDetailIndexView({ status: 'COMPLETED', versionId: 'v1', chunkCount: 5, enabledChunkCount: 3 }).label, '可检索')
  assert.equal(docDetailIndexView({ status: 'PROCESSING', versionId: 'v1', enabledChunkCount: 3 }).label, '旧版本可检索 · 重新解析中')
  assert.equal(docDetailIndexView({ status: 'PENDING', versionId: null, enabledChunkCount: 0 }).label, '待处理')
})

test('任务面板：传输阶段状态与可执行操作', () => {
  assert.equal(deriveUploadTaskView({ stage: 'pending' }).label, '等待上传')
  const uploading = deriveUploadTaskView({ stage: 'uploading', progress: 30, progressKnown: true })
  assert.equal(uploading.label, '上传中')
  assert.match(uploading.detail, /30%/)
  assert.deepEqual(deriveUploadTaskView({ stage: 'uploading', progressKnown: false }).actions, ['cancelUpload'])
  const failed = deriveUploadTaskView({ stage: 'transfer_failed', error: '网络中断' })
  assert.equal(failed.label, '传输失败')
  assert.deepEqual(failed.actions, ['retryUpload', 'remove'])
  assert.equal(deriveUploadTaskView({ stage: 'cancelled' }).label, '已取消')
})

test('任务面板：受理后待处理、处理中、可检索、失败、取消', () => {
  const pending = deriveUploadTaskView({ stage: 'accepted', serverStatus: 'PENDING', searchable: false })
  assert.equal(pending.label, '待处理')
  assert.deepEqual(pending.actions, ['cancelServer'])
  assert.equal(deriveUploadTaskView({ stage: 'accepted', serverStatus: 'PROCESSING', searchable: false }).label, '处理中')
  const ready = deriveUploadTaskView({ stage: 'accepted', serverStatus: 'COMPLETED', searchable: true })
  assert.equal(ready.label, '可检索')
  const failed = deriveUploadTaskView({
    stage: 'accepted', serverStatus: 'FAILED', searchable: false,
    errorMessage: '文件解析失败', taskError: 'fallback'
  })
  assert.equal(failed.label, '解析失败')
  assert.equal(failed.detail, '文件解析失败')
  assert.deepEqual(failed.actions, ['reparse', 'remove'])
  const cancelled = deriveUploadTaskView({ stage: 'accepted', serverStatus: 'CANCELLED', searchable: false })
  assert.equal(cancelled.label, '已取消')
  assert.deepEqual(cancelled.actions, ['reparse', 'remove'])
})

test('任务面板：重解析时同时显示旧版本可检索与重新解析中', () => {
  const view = deriveUploadTaskView({ stage: 'accepted', serverStatus: 'PROCESSING', searchable: true })
  assert.equal(view.label, '旧版本可检索 · 重新解析中')
  assert.equal(view.oldVersionSearchable, true)
  const failedWithOld = deriveUploadTaskView({ stage: 'accepted', serverStatus: 'FAILED', searchable: true, taskError: '超时' })
  assert.equal(failedWithOld.label, '解析失败')
  assert.match(failedWithOld.detail, /旧版本仍可检索/)
})

test('任务面板：状态查询失败保留最近已知状态，不误标解析失败', () => {
  const view = deriveUploadTaskView({
    stage: 'accepted', serverStatus: 'PROCESSING', searchable: false, statusError: '网络异常'
  })
  assert.equal(view.label, '状态暂时无法获取')
  assert.equal(view.key, 'status_unavailable')
  assert.match(view.detail, /处理中/)
  assert.deepEqual(view.actions, ['refresh'])
  assert.notEqual(view.key, 'failed')
})

test('任务面板：重复上传复用标记', () => {
  const view = deriveUploadTaskView({
    stage: 'accepted', serverStatus: 'COMPLETED', searchable: true, duplicate: true, duplicateStatus: 'COMPLETED'
  })
  assert.deepEqual(view.tags, ['复用已有文档'])
  const activeDup = deriveUploadTaskView({
    stage: 'accepted', serverStatus: 'PENDING', searchable: false, duplicate: true, duplicateStatus: 'PENDING'
  })
  assert.deepEqual(activeDup.tags, ['复用已有文档 · 跟踪已有任务'])
})

test('仅轮询已受理且未结束的任务', () => {
  assert.equal(needsStatusPolling({ stage: 'pending' }), false)
  assert.equal(needsStatusPolling({ stage: 'transfer_failed' }), false)
  assert.equal(needsStatusPolling({ stage: 'accepted', kbId: 'k', documentId: 'd', serverStatus: 'PENDING', searchable: false }), true)
  assert.equal(needsStatusPolling({ stage: 'accepted', kbId: 'k', documentId: 'd', serverStatus: 'COMPLETED', searchable: true }), false)
  assert.equal(needsStatusPolling({ stage: 'accepted', kbId: 'k', documentId: 'd', serverStatus: 'COMPLETED', searchable: null }), true)
  assert.equal(needsStatusPolling({ stage: 'accepted', kbId: 'k', documentId: 'd', serverStatus: 'FAILED', searchable: false }), false)
  assert.equal(needsStatusPolling({ stage: 'accepted', kbId: 'k', documentId: 'd', serverStatus: 'CANCELLED', searchable: false }), false)
})

test('刷新恢复只保存跟踪标识，不保存文件名和状态', () => {
  const items = [
    { stage: 'uploading', kbId: 'k', documentId: 'd0', fileName: '传输中.md' },
    { stage: 'accepted', kbId: 'k', documentId: 'd1', taskId: 't1', serverStatus: 'PENDING', searchable: null, title: '私有标题', fileName: '私密.md' },
    { stage: 'accepted', kbId: 'k', documentId: 'd2', taskId: 't2', serverStatus: 'COMPLETED', searchable: true, title: '已完成' },
    { stage: 'accepted', kbId: 'k', documentId: 'd1', taskId: 't1', serverStatus: 'PENDING', searchable: null }
  ]
  const snapshot = serializeTrackStore('u1', items)
  assert.deepEqual(snapshot, {
    ownerId: 'u1',
    items: [{ kbId: 'k', documentId: 'd1', taskId: 't1' }]
  })
  assert.equal(JSON.stringify(snapshot).includes('私密'), false)
  assert.deepEqual(parseTrackStore(JSON.stringify(snapshot)), snapshot)
  assert.equal(parseTrackStore('not-json'), null)
  assert.equal(parseTrackStore(''), null)
})
