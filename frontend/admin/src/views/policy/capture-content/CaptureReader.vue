<template>
  <article class="art-card p-5 md:p-6" aria-label="抓取正文详情">
    <div v-if="error">
      <p role="alert" class="m-0 text-sm text-g-700">{{ error }}</p>
      <ElButton v-if="validId" link type="primary" class="mt-2" @click="reload++">重试</ElButton>
    </div>
    <ElSkeleton v-else-if="!detail" :rows="8" animated />
    <template v-else>
      <h3 class="m-0 break-words text-xl font-semibold text-g-900">{{ detail.title || '（无标题）' }}</h3>
      <div class="mb-2 mt-3 flex flex-wrap gap-x-4 gap-y-1 text-sm">
        <a v-if="sourceUrl" class="text-theme" :href="sourceUrl" target="_blank" rel="noopener noreferrer">来源页面</a>
        <a v-if="detail.markdownKey" class="text-theme" :href="objectUrl(detail.markdownKey, true, markdownName)">下载完整 Markdown</a>
        <a v-if="detail.normalizedHtmlKey" class="text-theme" :href="objectUrl(detail.normalizedHtmlKey)" target="_blank" rel="noopener noreferrer">规范化 HTML</a>
        <a v-if="detail.rawPageKey" class="text-theme" :href="objectUrl(detail.rawPageKey)" target="_blank" rel="noopener noreferrer">原始 HTML</a>
      </div>
      <ElTabs>
        <ElTabPane label="正文">
          <pre v-if="detail.markdown" class="capture-body">{{ detail.markdown }}</pre>
          <p v-else class="text-sm text-g-600">{{ detail.markdownError || '该记录暂无 Markdown 正文' }}</p>
        </ElTabPane>
        <ElTabPane :label="`附件（${attachments.length}）`" lazy>
          <ul v-if="attachments.length" class="m-0 list-none p-0">
            <li v-for="file in attachments" :key="file.attachmentId" class="capture-file">
              <div class="min-w-0">
                <div class="break-words text-sm text-g-900">{{ file.anchorText || file.originalUrl || '未命名附件' }}</div>
                <div class="mt-1 text-xs text-g-600">
                  {{ attachmentStatus(file.downloadStatus) }}<template v-if="file.sizeBytes != null"> · {{ file.sizeBytes.toLocaleString() }} 字节</template>
                </div>
                <p v-if="file.errorMessage" class="mb-0 mt-1 break-words text-xs text-orange-600">{{ file.errorMessage }}</p>
              </div>
              <a v-if="file.rawKey && file.downloadStatus?.toUpperCase() === 'SUCCESS'" class="shrink-0 text-sm text-theme" :href="objectUrl(file.rawKey, true)">下载</a>
            </li>
          </ul>
          <p v-else class="text-sm text-g-600">该记录暂无附件</p>
        </ElTabPane>
        <ElTabPane label="JSON" lazy>
          <pre class="capture-json">{{ formattedJson }}</pre>
        </ElTabPane>
      </ElTabs>
    </template>
  </article>
</template>

<script setup lang="ts">
  import { fetchCaptureGuide, type CaptureAttachment, type CaptureGuideDetail } from '@/api/policy'

  const props = defineProps<{ guideId: number; runId: number; siteCode: string }>()
  const detail = ref<CaptureGuideDetail | null>(null)
  const error = ref('')
  const reload = ref(0)
  const validId = computed(() => Number.isSafeInteger(props.guideId) && props.guideId > 0)
  const sourceUrl = computed(() => {
    const url = detail.value?.url
    return url && /^https?:\/\//i.test(url) ? url : undefined
  })
  const formattedJson = computed(() => JSON.stringify(detail.value, null, 2))
  const attachments = computed(() => {
    const files = new Map<string, CaptureAttachment>()
    for (const link of detail.value?.attachmentInfo || []) {
      files.set(link.attachment_id, {
        attachmentId: link.attachment_id,
        anchorText: link.anchor_text,
        originalUrl: link.url,
        rawKey: link.raw_path,
        sizeBytes: link.raw_bytes,
        downloadStatus: link.download_status,
        errorMessage: link.error_message
      })
    }
    for (const file of detail.value?.attachments || []) {
      files.set(file.attachmentId, file)
    }
    return Array.from(files.values())
  })

  const objectUrl = (key: string, download = false, name = '') =>
    `/api/ai/admin/objects?key=${encodeURIComponent(key)}${download ? '&download=true' : ''}${name ? `&name=${encodeURIComponent(name)}` : ''}`

  const markdownName = computed(() => `${(detail.value?.title || '正文').replace(/[\\/:*?"<>|]/g, '_')}.md`)

  function attachmentStatus(status?: string) {
    switch (status?.toUpperCase()) {
      case 'SUCCESS': return '已下载'
      case 'FAILED': return '下载失败'
      case 'PENDING': return '待下载'
      default: return status || '状态未知'
    }
  }

  watch(() => [props.guideId, props.runId, props.siteCode, reload.value] as const, async ([id, run, site], _, onCleanup) => {
    detail.value = null
    error.value = ''
    if (!validId.value) {
      error.value = '抓取记录编号无效'
      return
    }
    const controller = new AbortController()
    onCleanup(() => controller.abort())
    try {
      const result = await fetchCaptureGuide(id, controller.signal)
      if (controller.signal.aborted) return
      if (result.runId !== run || result.siteCode !== site) {
        error.value = '这条抓取记录不属于当前批次'
        return
      }
      detail.value = result
    } catch {
      if (!controller.signal.aborted) error.value = '读取抓取内容失败，请重试'
    }
  }, { immediate: true })
</script>

<style scoped>
  .capture-body,
  .capture-json {
    margin: 0;
    padding: 16px;
    border-radius: 6px;
    background-color: var(--el-fill-color-light);
    color: var(--el-text-color-primary);
    overflow-wrap: anywhere;
    white-space: pre-wrap;
  }

  .capture-body {
    font-family: inherit;
    font-size: 15px;
    line-height: 1.8;
  }

  .capture-json {
    font-size: 13px;
    line-height: 1.6;
  }

  .capture-file {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 12px;
    padding: 12px 0;
    border-block-end: 1px solid var(--el-border-color-lighter);
  }
</style>
