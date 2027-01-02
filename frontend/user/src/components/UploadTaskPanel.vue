<template>
  <Teleport to="body">
    <button
      v-if="tasks.length"
      type="button"
      class="upload-task-fab"
      :aria-expanded="state.panelOpen"
      aria-controls="upload-task-panel"
      @click="toggleTaskPanel()"
    >
      上传任务
      <span v-if="activeCount" class="upload-task-badge">{{ activeCount }}</span>
    </button>
    <aside
      v-if="tasks.length && state.panelOpen"
      id="upload-task-panel"
      class="upload-task-panel"
      aria-label="上传任务"
    >
      <header class="upload-task-head">
        <div>
          <strong>上传任务</strong>
          <span class="upload-task-summary">进行中 {{ activeCount }} · 共 {{ tasks.length }}</span>
        </div>
        <div class="upload-task-head-actions">
          <button v-if="hasFinished" type="button" class="pick-link" @click="clearFinishedUploads">清除已完成</button>
          <button type="button" class="pick-close" aria-label="收起上传任务" @click="toggleTaskPanel(false)">×</button>
        </div>
      </header>
      <div class="upload-task-list">
        <article v-for="row in rows" :key="row.item.localId" class="upload-task-item" :class="`tone-${row.view.tone}`">
          <div class="upload-task-title" :title="displayName(row.item)">{{ displayName(row.item) }}</div>
          <div class="upload-task-meta">
            <span class="upload-task-kb" :title="row.item.kbId">{{ row.item.kbName || '知识库' }}</span>
            <span v-if="showFileName(row.item)" class="upload-task-file" :title="row.item.fileName">{{ row.item.fileName }}</span>
          </div>
          <div class="upload-task-state-line">
            <span class="upload-status" :class="`status-${row.view.tone}`">{{ row.view.label }}</span>
            <span v-for="tag in row.view.tags" :key="tag" class="upload-tag">{{ tag }}</span>
            <span v-if="row.item.attempts > 1" class="upload-tag">第 {{ row.item.attempts }} 次</span>
          </div>
          <div
            v-if="row.item.stage === 'uploading'"
            class="upload-progress"
            :class="{ indeterminate: !row.item.progressKnown }"
            role="progressbar"
            :aria-valuenow="row.item.progressKnown ? row.item.progress : undefined"
            aria-valuemin="0"
            aria-valuemax="100"
            :aria-label="`${displayName(row.item)} 上传进度`"
          >
            <span :style="row.item.progressKnown ? { width: `${row.item.progress}%` } : undefined"></span>
          </div>
          <p v-if="row.view.detail" class="upload-task-detail" :title="row.view.detail">{{ row.view.detail }}</p>
          <p v-if="row.item.statusError" class="upload-task-warn" role="status">
            状态暂时无法获取：{{ row.item.statusError }}（展示最近一次已知状态）
          </p>
          <p v-if="row.item.actionError" class="upload-task-error" role="alert">{{ row.item.actionError }}</p>
          <div v-if="row.view.actions.length" class="upload-task-actions">
            <button
              v-for="action in row.view.actions"
              :key="action"
              type="button"
              class="upload-action"
              :class="{ danger: action === 'remove' || action === 'cancelServer' || action === 'cancelUpload' }"
              :disabled="isActionBusy(row.item, action)"
              @click="runAction(action, row.item)"
            >{{ actionLabel(action, row.item) }}</button>
          </div>
        </article>
      </div>
    </aside>
  </Teleport>
</template>

<script setup>
import { computed } from 'vue'
import { uploadTaskState as state, cancelUploadTask, retryUploadTask, reparseUploadTask, refreshUploadTask, removeUploadTask, clearFinishedUploads, toggleTaskPanel } from '../stores/uploadTasks.js'
import { deriveUploadTaskView, needsStatusPolling } from '../utils/kbWorkbench.js'

const tasks = computed(() => state.tasks)
const rows = computed(() => state.tasks.map((item) => ({ item, view: deriveUploadTaskView(item) })))
const activeCount = computed(() => state.tasks.filter((item) => {
  if (item.stage === 'pending' || item.stage === 'uploading') return true
  if (item.stage === 'accepted' && needsStatusPolling(item)) return true
  return false
}).length)
const hasFinished = computed(() => rows.value.some((row) => row.item.stage === 'accepted'
  && row.item.searchable !== null && row.item.searchable !== undefined
  && ['ready', 'completed-empty', 'failed', 'cancelled'].includes(row.view.key)))

function displayName(item) {
  return item.title || item.fileName || (item.restoring ? '正在读取文档信息…' : '文档')
}

function showFileName(item) {
  return Boolean(item.fileName) && item.fileName !== item.title
}

function isActionBusy(item, action) {
  if (action === 'cancelServer' && item.actionBusy === 'cancel') return true
  if (action === 'reparse' && item.actionBusy === 'reparse') return true
  if (action === 'refresh' && item.detailLoading) return true
  return false
}

function actionLabel(action, item) {
  if (action === 'cancelServer' && item.actionBusy === 'cancel') return '取消中…'
  if (action === 'reparse' && item.actionBusy === 'reparse') return '提交中…'
  if (action === 'refresh' && item.detailLoading) return '刷新中…'
  return {
    cancelLocal: '取消',
    cancelUpload: '取消传输',
    cancelServer: '取消处理',
    retryUpload: '重试上传',
    reparse: '重新解析',
    remove: '移除',
    refresh: '刷新状态'
  }[action] || action
}

function runAction(action, item) {
  if (action === 'cancelLocal' || action === 'cancelUpload' || action === 'cancelServer') return cancelUploadTask(item.localId)
  if (action === 'retryUpload') return retryUploadTask(item.localId)
  if (action === 'reparse') return reparseUploadTask(item.localId)
  if (action === 'refresh') return refreshUploadTask(item.localId)
  if (action === 'remove') return removeUploadTask(item.localId)
  return undefined
}
</script>

<style scoped>
.upload-task-fab {
  position: fixed;
  right: 20px;
  bottom: 88px;
  z-index: 90;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 1px solid #dbe7ff;
  border-radius: 999px;
  background: #fff;
  color: #2563eb;
  padding: 9px 14px;
  font-size: 13px;
  font-weight: 600;
  box-shadow: 0 8px 24px rgba(37, 99, 235, 0.16);
  cursor: pointer;
}
.upload-task-badge {
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  border-radius: 999px;
  background: #2563eb;
  color: #fff;
  font-size: 11px;
  line-height: 18px;
  text-align: center;
}
.upload-task-panel {
  position: fixed;
  right: 20px;
  bottom: 136px;
  z-index: 91;
  width: min(380px, calc(100vw - 24px));
  max-height: min(62vh, 560px);
  display: flex;
  flex-direction: column;
  background: #fff;
  border: 1px solid #e2e8f0;
  border-radius: 14px;
  box-shadow: 0 20px 60px rgba(15, 23, 42, 0.2);
  color: #1e293b;
  overflow: hidden;
}
.upload-task-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 12px 14px;
  border-bottom: 1px solid #eef2f7;
  background: #f8fafc;
}
.upload-task-head strong { font-size: 14px; }
.upload-task-summary { margin-left: 8px; font-size: 12px; color: #64748b; }
.upload-task-head-actions { display: flex; align-items: center; gap: 8px; }
.pick-link { border: none; background: transparent; color: #2563eb; font-size: 12px; padding: 0; cursor: pointer; }
.pick-close { border: none; width: 24px; height: 24px; border-radius: 50%; background: #e2e8f0; color: #475569; font-size: 16px; line-height: 1; cursor: pointer; }
.upload-task-list { overflow-y: auto; padding: 8px; display: flex; flex-direction: column; gap: 8px; }
.upload-task-item { border: 1px solid #e8edf5; border-radius: 10px; padding: 10px 11px; background: #fff; display: flex; flex-direction: column; gap: 5px; }
.upload-task-title { font-size: 13px; font-weight: 600; color: #1e293b; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.upload-task-meta { display: flex; gap: 6px; flex-wrap: wrap; font-size: 11px; color: #64748b; }
.upload-task-kb { padding: 1px 6px; border-radius: 4px; background: #eef4ff; color: #2563eb; max-width: 180px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.upload-task-file { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 220px; }
.upload-task-state-line { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
.upload-status { font-size: 11px; padding: 1px 6px; border-radius: 4px; white-space: nowrap; }
.status-completed { background: #ecfdf5; color: #047857; }
.status-pending { background: #fef3c7; color: #b45309; }
.status-processing { background: #eaf1ff; color: #2563eb; }
.status-failed { background: #fef2f2; color: #b91c1c; }
.status-cancelled { background: #f1f5f9; color: #64748b; }
.status-warning { background: #fff7ed; color: #c2410c; }
.upload-tag { font-size: 10px; padding: 1px 5px; border-radius: 4px; background: #f1f5f9; color: #475569; white-space: nowrap; }
.upload-progress { height: 4px; border-radius: 999px; background: #e2e8f0; overflow: hidden; position: relative; }
.upload-progress span { display: block; height: 100%; background: #2563eb; border-radius: inherit; transition: width 0.2s; }
.upload-progress.indeterminate span { width: 40%; animation: uploadSlide 1.2s ease-in-out infinite; }
@keyframes uploadSlide {
  0% { transform: translateX(-110%); }
  100% { transform: translateX(260%); }
}
.upload-task-detail { margin: 0; font-size: 12px; line-height: 1.5; color: #475569; word-break: break-word; }
.upload-task-warn { margin: 0; font-size: 12px; line-height: 1.5; color: #c2410c; word-break: break-word; }
.upload-task-error { margin: 0; font-size: 12px; line-height: 1.5; color: #b91c1c; word-break: break-word; }
.upload-task-actions { display: flex; gap: 10px; flex-wrap: wrap; padding-top: 2px; }
.upload-action { border: none; background: transparent; padding: 0; color: #2563eb; font-size: 12px; cursor: pointer; }
.upload-action:hover { text-decoration: underline; }
.upload-action.danger { color: #b91c1c; }
.upload-action:disabled { opacity: 0.5; cursor: not-allowed; text-decoration: none; }
@media (max-width: 640px) {
  .upload-task-fab { right: 12px; bottom: 96px; }
  .upload-task-panel { right: 12px; bottom: 140px; }
}
</style>
