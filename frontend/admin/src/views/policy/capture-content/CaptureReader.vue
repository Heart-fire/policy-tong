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
          <div v-if="renderedBody" class="capture-body" @click="previewFromBody" v-html="renderedBody"></div>
          <p v-else class="text-sm text-g-600">{{ detail.markdownError || '该记录暂无 Markdown 正文' }}</p>
        </ElTabPane>
        <ElTabPane :label="`附件（${attachments.length}）`" lazy>
          <template v-if="attachments.length">
            <section v-if="images.length" aria-label="图片附件">
              <h4 class="capture-group-heading">图片</h4>
              <ul class="capture-gallery">
                <li v-for="(image, index) in images" :key="image.file.attachmentId" class="capture-image-card">
                  <button type="button" class="capture-thumbnail" :aria-label="`查看大图：${image.name}`"
                    @click="openPreview(index, $event.currentTarget)">
                    <img :src="image.url" alt="" loading="lazy" decoding="async"
                      @error="unavailableImages.add(image.url)" v-if="!unavailableImages.has(image.url)" />
                    <span v-else>缩略图暂不可用</span>
                  </button>
                  <div class="capture-image-label">
                    <div class="min-w-0">
                      <div class="break-words text-sm text-g-900">{{ image.name }}</div>
                      <div class="mt-1 text-xs text-g-600">{{ attachmentDetails(image.file) }}</div>
                    </div>
                    <a class="shrink-0 text-sm text-theme" :href="image.download" :aria-label="`下载 ${image.name}`">下载</a>
                  </div>
                </li>
              </ul>
            </section>
            <section v-if="files.length" aria-label="文件附件">
              <h4 class="capture-group-heading">文件</h4>
              <ul class="m-0 list-none p-0">
                <li v-for="file in files" :key="file.attachmentId" class="capture-file">
                  <span class="capture-file-type">{{ fileType(file) }}</span>
                  <div class="min-w-0 flex-1">
                    <div class="break-words text-sm text-g-900">{{ attachmentName(file) }}</div>
                    <div class="mt-1 text-xs text-g-600">{{ attachmentDetails(file) }}</div>
                    <p v-if="file.errorMessage" class="mb-0 mt-1 break-words text-xs text-orange-600">{{ file.errorMessage }}</p>
                  </div>
                  <a v-if="isDownloaded(file) && file.rawKey" class="shrink-0 text-sm text-theme"
                    :href="objectUrl(file.rawKey, true, file.anchorText)" :aria-label="`下载 ${attachmentName(file)}`">下载</a>
                </li>
              </ul>
            </section>
          </template>
          <p v-else class="text-sm text-g-600">该记录暂无附件</p>
        </ElTabPane>
        <ElTabPane label="JSON" lazy>
          <pre class="capture-json">{{ formattedJson }}</pre>
        </ElTabPane>
      </ElTabs>
      <ElImageViewer v-if="previewIndex !== null" :url-list="imageUrls" :initial-index="previewIndex"
        teleported show-progress @close="closePreview" />
    </template>
  </article>
</template>

<script setup lang="ts">
  import DOMPurify from 'dompurify'
  import { Marked } from 'marked'
  import { fetchCaptureGuide, type CaptureAttachment, type CaptureGuideDetail } from '@/api/policy'

  const markdown = new Marked({ gfm: true })
  const imageExtension = /\.(?:avif|bmp|gif|jpe?g|png|webp|ico)(?:[?#]|$)/i
  const imageType = /^image\/(?:avif|bmp|gif|jpe?g|pjpeg|png|x-png|webp|x-icon|vnd\.microsoft\.icon)$/
  const props = defineProps<{ guideId: number; runId: number; siteCode: string }>()
  const detail = ref<CaptureGuideDetail | null>(null)
  const error = ref('')
  const reload = ref(0)
  const previewIndex = ref<number | null>(null)
  const unavailableImages = reactive(new Set<string>())
  let previewTrigger: HTMLElement | null = null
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
        finalUrl: link.final_url,
        placeholder: link.placeholder,
        contentType: link.content_type,
        relationHint: link.relation_hint,
        rawKey: link.raw_path,
        sizeBytes: link.raw_bytes,
        downloadStatus: link.download_status,
        errorMessage: link.error_message
      })
    }
    for (const file of detail.value?.attachments || []) {
      const fallback = files.get(file.attachmentId)
      files.set(file.attachmentId, {
        ...fallback, ...file,
        contentType: file.contentType || fallback?.contentType,
        placeholder: file.placeholder || fallback?.placeholder
      })
    }
    return Array.from(files.values())
  })

  const objectUrl = (key: string, download = false, name = '') =>
    `/api/ai/admin/objects?key=${encodeURIComponent(key)}${download ? '&download=true' : ''}${name ? `&name=${encodeURIComponent(name)}` : ''}`

  const images = computed(() => attachments.value.flatMap(file => {
    if (!file.rawKey || !isDownloaded(file) || !isImage(file)) return []
    return [{
      file,
      name: attachmentName(file),
      url: objectUrl(file.rawKey),
      download: objectUrl(file.rawKey, true, file.anchorText)
    }]
  }))
  const imageUrls = computed(() => images.value.map(image => image.url))
  const files = computed(() => attachments.value.filter(file => !isDownloaded(file) || !file.rawKey || !isImage(file)))
  const markdownName = computed(() => `${(detail.value?.title || '正文').replace(/[\\/:*?"<>|]/g, '_')}.md`)

  const renderedBody = computed(() => {
    if (!detail.value?.markdown) return ''
    const body = DOMPurify.sanitize(markdown.parse(detail.value.markdown, { async: false }), {
      RETURN_DOM_FRAGMENT: true,
      ALLOWED_TAGS: [
        'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'p', 'br', 'hr', 'ul', 'ol', 'li', 'strong', 'em', 'del',
        'blockquote', 'pre', 'code', 'a', 'img', 'table', 'thead', 'tbody', 'tr', 'th', 'td'
      ],
      ALLOWED_ATTR: ['alt', 'href', 'src', 'start', 'colspan', 'rowspan'],
      ALLOW_DATA_ATTR: false,
      ALLOW_ARIA_ATTR: false
    })
    const first = body.firstElementChild
    if (first?.tagName === 'H1' && first.textContent?.trim() === detail.value.title?.trim()) first.remove()

    const imageByUrl = new Map<string, number>()
    const imageByPlaceholder = new Map<string, number>()
    const imageByName = new Map<string, number>()
    const fileByPlaceholder = new Map(files.value.filter(file => file.placeholder && file.rawKey && isDownloaded(file))
      .map(file => [file.placeholder, file]))
    images.value.forEach((image, index) => {
      for (const value of [image.file.originalUrl, image.file.finalUrl]) {
        const url = webUrl(value)
        if (url) imageByUrl.set(url, index)
      }
      if (image.file.placeholder) imageByPlaceholder.set(image.file.placeholder, index)
      imageByName.set(image.name, index)
    })

    for (const link of Array.from(body.querySelectorAll('a'))) {
      const url = webUrl(link.getAttribute('href'))
      if (!url) {
        link.replaceWith(...Array.from(link.childNodes))
        continue
      }
      link.href = url
      link.target = '_blank'
      link.rel = 'noopener noreferrer'
      const index = imageByUrl.get(url)
      if (index !== undefined && !link.querySelector('img')) {
        const button = imageButton(index, false)
        button.textContent = link.textContent || images.value[index].name
        link.replaceWith(button)
      }
    }

    for (const image of Array.from(body.querySelectorAll('img'))) {
      const url = webUrl(image.getAttribute('src'))
      const index = url ? imageByUrl.get(url) : undefined
      if (index === undefined) {
        image.replaceWith(image.alt || '图片未归档')
      } else {
        const button = imageButton(index, true)
        const link = image.parentElement?.closest('a')
        if (link) link.replaceWith(button)
        else image.replaceWith(button)
      }
    }

    const walker = document.createTreeWalker(body, NodeFilter.SHOW_TEXT, {
      acceptNode: node => node.parentElement?.closest('pre, code, a, button')
        ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT
    })
    const attachmentNodes: Text[] = []
    while (walker.nextNode()) {
      const node = walker.currentNode as Text
      if (node.data.includes('{{attachment:')) attachmentNodes.push(node)
    }
    for (const node of attachmentNodes) {
      const parts = node.data.split(/(\{\{attachment:[a-f0-9]{64}\}\})/gi)
      node.replaceWith(...parts.map(part => {
        const index = imageByPlaceholder.get(part)
        if (index !== undefined) return imageButton(index, true)
        const file = fileByPlaceholder.get(part)
        if (!file?.rawKey) return part
        const link = document.createElement('a')
        link.href = objectUrl(file.rawKey, true, file.anchorText)
        link.textContent = attachmentName(file)
        return link
      }))
    }

    for (const paragraph of Array.from(body.querySelectorAll('p, li'))) {
      if (paragraph.tagName === 'LI' && paragraph.querySelector('p, li')) continue
      const sampleName = paragraph.textContent?.match(/(?:^|；)结果样本：([^；\n]+)/)?.[1]?.trim()
      const index = sampleName ? imageByName.get(sampleName) : undefined
      if (index === undefined) continue
      if (paragraph.tagName === 'LI') paragraph.append(imageButton(index, true))
      else paragraph.after(imageButton(index, true))
    }
    for (const table of Array.from(body.querySelectorAll('table'))) {
      const wrapper = document.createElement('div')
      wrapper.className = 'capture-table'
      wrapper.tabIndex = 0
      wrapper.setAttribute('role', 'region')
      wrapper.setAttribute('aria-label', '正文表格')
      table.replaceWith(wrapper)
      wrapper.append(table)
    }
    const template = document.createElement('template')
    template.content.append(body)
    return template.innerHTML
  })

  function webUrl(value?: string | null) {
    if (!value) return undefined
    try {
      const url = new URL(value, sourceUrl.value)
      return ['https:', 'http:'].includes(url.protocol) ? url.href : undefined
    } catch {
      return undefined
    }
  }

  function imageButton(index: number, thumbnail: boolean) {
    const image = images.value[index]
    const button = document.createElement('button')
    button.type = 'button'
    button.dataset.imageIndex = String(index)
    button.setAttribute('aria-label', `查看大图：${image.name}`)
    button.className = thumbnail ? 'capture-inline-image' : 'capture-image-link'
    if (thumbnail) {
      const thumbnailImage = document.createElement('img')
      thumbnailImage.alt = image.name
      thumbnailImage.loading = 'lazy'
      thumbnailImage.decoding = 'async'
      thumbnailImage.src = image.url
      button.append(thumbnailImage)
    }
    return button
  }

  function isDownloaded(file: CaptureAttachment) {
    return file.downloadStatus?.toUpperCase() === 'SUCCESS'
  }

  function isImage(file: CaptureAttachment) {
    const mime = file.contentType?.split(';', 1)[0]?.trim().toLowerCase()
    if (mime && mime !== 'application/octet-stream' && mime !== 'binary/octet-stream') return imageType.test(mime)
    return [file.anchorText, file.originalUrl, file.rawKey].some(value => value && imageExtension.test(value))
  }

  function attachmentName(file: CaptureAttachment) {
    return file.anchorText || file.originalUrl || '未命名附件'
  }

  function fileType(file: CaptureAttachment) {
    if (isImage(file)) return '图片'
    const ext = (file.anchorText || file.originalUrl)?.match(/\.(pdf|docx?|xlsx?|pptx?|zip|txt)(?:[?#]|$)/i)?.[1]
    return ext?.toUpperCase() || '文件'
  }

  function attachmentDetails(file: CaptureAttachment) {
    const labels = [attachmentStatus(file.downloadStatus)]
    if (file.relationHint === 'flowchart') labels.unshift('流程图')
    if (file.sizeBytes != null) labels.push(`${file.sizeBytes.toLocaleString()} 字节`)
    return labels.join(' · ')
  }

  function openPreview(index: number, trigger: EventTarget | null) {
    if (!images.value[index]) return
    previewTrigger = trigger instanceof HTMLElement ? trigger : null
    previewIndex.value = index
  }

  function closePreview() {
    previewIndex.value = null
    nextTick(() => previewTrigger?.focus())
  }

  function previewFromBody(event: MouseEvent) {
    const trigger = event.target instanceof Element ? event.target.closest<HTMLButtonElement>('button[data-image-index]') : null
    if (trigger) openPreview(Number(trigger.dataset.imageIndex), trigger)
  }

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
    previewIndex.value = null
    previewTrigger = null
    unavailableImages.clear()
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
    max-width: 880px;
    margin-inline: auto;
    padding: 6px 0 20px;
    color: var(--el-text-color-primary);
    overflow-wrap: anywhere;
    font-size: 15px;
    line-height: 1.85;
  }

  .capture-body :deep(h1),
  .capture-body :deep(h2),
  .capture-body :deep(h3),
  .capture-body :deep(h4),
  .capture-body :deep(h5),
  .capture-body :deep(h6) {
    margin: 1.4em 0 0.55em;
    color: var(--el-text-color-primary);
    font-weight: 650;
    line-height: 1.45;
  }

  .capture-body :deep(h1) {
    font-size: 23px;
  }

  .capture-body :deep(h2) {
    padding-bottom: 7px;
    border-bottom: 1px solid var(--el-border-color-lighter);
    font-size: 19px;
  }

  .capture-body :deep(h3) {
    font-size: 16px;
  }

  .capture-body > :deep(:first-child) {
    margin-top: 0;
  }

  .capture-body :deep(p),
  .capture-body :deep(ul),
  .capture-body :deep(ol),
  .capture-body :deep(blockquote),
  .capture-body :deep(pre),
  .capture-body :deep(.capture-table) {
    margin-block: 0 0.9em;
  }

  .capture-body :deep(ul),
  .capture-body :deep(ol) {
    padding-inline-start: 1.55em;
    list-style: revert;
  }

  .capture-body :deep(blockquote) {
    padding: 9px 13px;
    border-inline-start: 3px solid var(--el-border-color);
    background: var(--el-fill-color-light);
  }

  .capture-body :deep(blockquote > :last-child) {
    margin-bottom: 0;
  }

  .capture-body :deep(pre) {
    overflow: auto;
    padding: 10px 13px;
    border-radius: 6px;
    background: var(--el-fill-color-light);
  }

  .capture-body :deep(a),
  .capture-body :deep(.capture-image-link) {
    color: var(--el-color-primary);
    text-decoration: underline;
    text-underline-offset: 3px;
  }

  .capture-body :deep(.capture-table) {
    overflow-x: auto;
    border: 1px solid var(--el-border-color-lighter);
    border-radius: 8px;
  }

  .capture-body :deep(table) {
    width: 100%;
    border-collapse: collapse;
    font-size: 14px;
  }

  .capture-body :deep(th),
  .capture-body :deep(td) {
    min-width: 96px;
    padding: 8px 12px;
    border-bottom: 1px solid var(--el-border-color-lighter);
    text-align: start;
    vertical-align: top;
  }

  .capture-body :deep(th) {
    background: var(--el-fill-color-light);
    font-weight: 600;
  }

  .capture-body :deep(tbody tr:last-child td) {
    border-bottom: 0;
  }

  .capture-body :deep(.capture-inline-image) {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    max-width: min(100%, 260px);
    margin-bottom: 14px;
    padding: 8px;
    border: 1px solid var(--el-border-color-light);
    border-radius: 8px;
    background: var(--el-fill-color-lighter);
    cursor: zoom-in;
  }

  .capture-body :deep(.capture-inline-image img) {
    width: auto;
    max-height: 176px;
    object-fit: contain;
  }

  .capture-body :deep(.capture-image-link) {
    max-width: 100%;
    text-align: start;
    cursor: zoom-in;
  }

  .capture-json {
    font-size: 13px;
    line-height: 1.6;
  }

  .capture-file {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 12px 0;
    border-block-end: 1px solid var(--el-border-color-lighter);
  }

  .capture-group-heading {
    margin: 0 0 10px;
    color: var(--el-text-color-primary);
    font-size: 14px;
    font-weight: 600;
  }

  section + section {
    margin-top: 20px;
  }

  .capture-gallery {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(min(100%, 192px), 1fr));
    gap: 12px;
    max-width: 900px;
    margin: 0;
    padding: 0;
    list-style: none;
  }

  .capture-image-card {
    min-width: 0;
    overflow: hidden;
    border: 1px solid var(--el-border-color-lighter);
    border-radius: 9px;
  }

  .capture-thumbnail {
    display: grid;
    width: 100%;
    height: 146px;
    place-items: center;
    padding: 8px;
    background: var(--el-fill-color-lighter);
    color: var(--el-text-color-secondary);
    font-size: 13px;
    cursor: zoom-in;
  }

  .capture-thumbnail img {
    width: 100%;
    height: 130px;
    object-fit: contain;
  }

  .capture-thumbnail:hover,
  .capture-body :deep(.capture-inline-image:hover) {
    background: var(--el-fill-color-light);
  }

  .capture-thumbnail:focus-visible,
  .capture-body :deep(button:focus-visible),
  .capture-body :deep(.capture-table:focus-visible) {
    outline: 2px solid var(--el-color-primary);
    outline-offset: -2px;
  }

  .capture-image-label {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    padding: 9px 11px;
  }

  .capture-file-type {
    min-width: 48px;
    padding: 3px 5px;
    border-radius: 5px;
    background: var(--el-fill-color-light);
    color: var(--el-text-color-secondary);
    font-size: 11px;
    font-weight: 600;
    text-align: center;
  }
</style>
