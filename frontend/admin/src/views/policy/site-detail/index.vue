<template>
  <div class="policy-site-detail">
    <!-- 顶部站点信息与操作 -->
    <div class="art-card p-5 mb-5">
      <div class="flex flex-wrap items-start justify-between gap-4">
        <div class="flex items-start gap-3">
          <ElButton circle plain aria-label="返回站点列表" @click="goBack">
            <ArtSvgIcon icon="ri:arrow-left-line" />
          </ElButton>
          <div>
            <div class="flex flex-wrap items-center gap-2">
              <h2 class="text-xl font-semibold text-g-900">{{ site?.name || '站点详情' }}</h2>
              <span class="policy-tag primary">已收录 {{ formatNum(site?.policyCount) }} 篇政策</span>
              <span v-if="crawling" class="policy-tag blue">抓取中</span>
              <span v-else-if="activeJob" class="policy-tag amber">任务执行中</span>
              <span v-else class="policy-tag gray">空闲</span>
            </div>
            <p class="text-xs text-g-600 mt-2">
              站点编码 {{ site?.siteCode || siteCode }} · 最近采集 {{ formatTime(site?.lastCrawledAt) }}
            </p>
          </div>
        </div>

        <div class="flex flex-wrap items-center gap-2">
          <ElButton type="primary" :loading="acting === 'crawl' || crawling" :disabled="crawling || !!activeJob" @click="openCrawlDialog">
            <ArtSvgIcon icon="ri:download-2-line" class="mr-1" />开始抓取
          </ElButton>
          <ElButton v-if="crawling && latestBatch" type="danger" plain :loading="acting === 'stop'" @click="handleStopCrawl(latestBatch.id)">停止抓取</ElButton>
          <ElButton :loading="loading" circle aria-label="刷新" @click="refreshAll">
            <ArtSvgIcon icon="ri:refresh-line" />
          </ElButton>
        </div>
      </div>
    </div>

    <div v-if="error" class="art-card p-5 mb-5 flex items-center justify-between gap-4">
      <span class="text-danger">{{ error }}</span>
      <ElButton type="primary" @click="refreshAll">重试</ElButton>
    </div>

    <!-- 统计卡 -->
    <ElRow :gutter="20" class="flex">
      <ElCol v-for="card in statCards" :key="card.label" :xs="24" :sm="12" :lg="6">
        <div class="art-card relative flex flex-col justify-center h-35 px-5 mb-5 max-sm:mb-4">
          <span class="text-g-700 text-sm">{{ card.label }}</span>
          <div class="text-[26px] font-medium mt-2 text-g-900">{{ card.value }}</div>
          <div class="text-xs text-g-600 mt-1">{{ card.sub }}</div>
          <div class="absolute top-0 bottom-0 right-5 m-auto size-12.5 rounded-xl flex-cc bg-theme/10">
            <ArtSvgIcon :icon="card.icon" class="text-xl text-theme" />
          </div>
        </div>
      </ElCol>
    </ElRow>

    <!-- 批次与政策台账 -->
    <div class="art-card p-5">
      <ElTabs v-model="activeTab" @tab-change="onTabChange">
        <ElTabPane label="抓取批次" name="reports">
          <ElTable :data="batches" v-loading="batchLoading" stripe style="width: 100%">
            <ElTableColumn prop="batchId" label="批次号" min-width="190" />
            <ElTableColumn label="触发" width="90">
              <template #default="{ row }">{{ row.triggerType === 'SCHEDULE' ? '定时' : '手动' }}</template>
            </ElTableColumn>
            <ElTableColumn label="抓取状态" width="110">
              <template #default="{ row }"><span class="policy-tag" :class="crawlTone(row.status)">{{ crawlLabel(row.status) }}</span></template>
            </ElTableColumn>
            <ElTableColumn label="解析状态" width="100">
              <template #default="{ row }"><span class="policy-tag" :class="jobTone(row.parseStatus)">{{ jobLabel(row.parseStatus) }}</span></template>
            </ElTableColumn>
            <ElTableColumn label="向量入库" width="100">
              <template #default="{ row }"><span class="policy-tag" :class="jobTone(row.vectorJobStatus)">{{ jobLabel(row.vectorJobStatus) }}</span></template>
            </ElTableColumn>
            <ElTableColumn label="总数" width="80" align="right"><template #default="{ row }">{{ formatNum(row.indexCount) }}</template></ElTableColumn>
            <ElTableColumn label="成功" width="80" align="right"><template #default="{ row }">{{ formatNum(row.successCount) }}</template></ElTableColumn>
            <ElTableColumn label="失败" width="80" align="right"><template #default="{ row }">{{ formatNum(row.failedCount) }}</template></ElTableColumn>
            <ElTableColumn label="开始时间" min-width="160"><template #default="{ row }">{{ formatTime(row.startedAt || row.createdAt) }}</template></ElTableColumn>
            <ElTableColumn label="结束时间" min-width="160"><template #default="{ row }">{{ formatTime(row.finishedAt) }}</template></ElTableColumn>
            <ElTableColumn label="操作" width="220" fixed="right">
              <template #default="{ row }">
                <ElButton link type="primary" @click="openBatch(row.id)">批次详情</ElButton>
                <ElButton link type="primary" @click="openCapturePage(row.id)">查看内容</ElButton>
                <ElButton v-if="row.status === 'RUNNING' || row.status === 'PENDING'" link type="danger" :disabled="acting === 'stop'" @click="handleStopCrawl(row.id)">停止</ElButton>
              </template>
            </ElTableColumn>
          </ElTable>
        </ElTabPane>

        <ElTabPane label="政策数据" name="policies">
          <ElTable :data="policies" v-loading="policyLoading" stripe style="width: 100%">
            <ElTableColumn prop="title" label="政策标题" min-width="320" show-overflow-tooltip />
            <ElTableColumn prop="documentNo" label="文号" min-width="150" show-overflow-tooltip />
            <ElTableColumn label="发布日期" width="120"><template #default="{ row }">{{ row.publishTime || '—' }}</template></ElTableColumn>
            <ElTableColumn label="最近变更" width="110">
              <template #default="{ row }">{{ changeLabel(row.latestChangeType) }}</template>
            </ElTableColumn>
            <ElTableColumn label="最近发现" min-width="160"><template #default="{ row }">{{ formatTime(row.lastSeenAt) }}</template></ElTableColumn>
          </ElTable>
          <div class="flex items-center justify-between mt-4 text-xs text-g-600">
            <span>共 {{ formatNum(policyTotal) }} 条 · 第 {{ policyOffset / policySize + 1 }} 页</span>
            <ElPagination
              layout="prev, pager, next"
              :total="policyTotal"
              :page-size="policySize"
              :current-page="policyOffset / policySize + 1"
              @current-change="onPolicyPage"
            />
          </div>
        </ElTabPane>
      </ElTabs>
    </div>

    <!-- 开始抓取弹窗 -->
    <ElDialog v-model="crawlDialog" title="开始抓取" width="min(480px, 92vw)" append-to-body>
      <ArtForm
        v-model="crawlForm"
        :items="crawlFormItems"
        label-position="top"
        :span="24"
        :show-reset="false"
        :show-submit="false"
      />
      <p class="text-xs text-g-600 m-0">
        抓取阶段只下载原文与附件并写入清单；不会自动解析或向量化，下载完成后可在批次详情中开始解析。
      </p>
      <template #footer>
        <ElButton :disabled="acting === 'crawl'" @click="crawlDialog = false">取消</ElButton>
        <ElButton type="primary" :loading="acting === 'crawl'" @click="submitCrawl">开始抓取</ElButton>
      </template>
    </ElDialog>

    <!-- 批次详情弹窗 -->
    <ElDialog v-model="batchDialog" :title="batchDetail?.batchId || '批次详情'" width="min(820px, 94vw)" append-to-body>
      <div v-if="batchDetail" class="batch-detail">
        <div class="flex flex-wrap gap-3 text-sm text-g-700 mb-3">
          <span class="policy-tag" :class="crawlTone(batchDetail.status)">{{ crawlLabel(batchDetail.status) }}</span>
          <span>批次号：{{ batchDetail.batchId }}</span>
          <span>阶段：{{ stageLabel(batchDetail.stage) }}</span>
          <span>成功 {{ batchDetail.successCount ?? '-' }} / 失败 {{ batchDetail.failedCount ?? '-' }}</span>
          <span>开始 {{ formatTime(batchDetail.startedAt) }}</span>
          <span>结束 {{ formatTime(batchDetail.finishedAt) }}</span>
        </div>
        <div v-if="batchDetail.stats?.guide" class="text-xs text-g-600 mb-3">
          新增 {{ batchDetail.stats.guide.new ?? 0 }} · 变更 {{ batchDetail.stats.guide.changed ?? 0 }} · 未变 {{ batchDetail.stats.guide.unchanged ?? 0 }}
        </div>
        <div class="pipeline-stage">
          <div class="stage-head">
            <div class="flex flex-wrap items-center gap-2">
              <strong>数据抓取</strong>
              <span class="policy-tag" :class="crawlTone(batchDetail.status)">{{ crawlLabel(batchDetail.status) }}</span>
            </div>
            <ElButton v-if="isActive(batchDetail.status)" size="small" type="danger" plain :loading="acting === 'stop'" @click="handleStopCrawl(batchDetail.id)">停止抓取</ElButton>
          </div>
          <ElProgress class="mt-2" :percentage="crawlPercent" />
          <p v-if="batchDetail.errorMessage" class="stage-msg">{{ batchDetail.errorMessage }}</p>
        </div>
        <div v-for="stage in processingStages" :key="stage.key" class="pipeline-stage">
          <div class="stage-head">
            <div class="flex flex-wrap items-center gap-2">
              <strong>{{ stage.title }}</strong>
              <span class="policy-tag" :class="jobTone(stage.job?.status)">{{ jobLabel(stage.job?.status) }}</span>
            </div>
            <ElButton
              v-if="stage.job && isActive(stage.job.status)"
              size="small"
              type="danger"
              plain
              :loading="acting === 'stop-batch'"
              :disabled="stage.job.stopRequested || !!acting"
              @click="handleStopBatchJob(stage.job.id)"
            >{{ stage.job.stopRequested ? '停止请求已提交' : '停止任务' }}</ElButton>
            <ElButton
              v-else
              size="small"
              :type="stage.key === 'parse' ? 'primary' : 'success'"
              plain
              :loading="acting === stage.key"
              :disabled="!canProcessBatch || !!acting"
              @click="handleBatchStage(stage.key)"
            >{{ stage.action }}</ElButton>
          </div>
          <p v-if="stage.job" class="stage-desc">{{ jobDesc(stage.job) }}</p>
          <p v-if="stage.job?.message && stage.job.status !== 'COMPLETED'" class="stage-msg">{{ stage.job.message }}</p>
          <ElProgress class="mt-2" :percentage="jobPercent(stage.job)" />
        </div>
        <div v-if="batchError" class="mt-2">
          <span class="stage-msg" role="alert">{{ batchError }}</span>
          <ElButton link type="primary" @click="refreshBatch(false)">重试</ElButton>
        </div>
        <details v-if="batchErrors.length" class="batch-errors mt-4">
          <summary class="text-sm font-semibold cursor-pointer">失败记录（{{ batchErrors.length }}）</summary>
          <ul>
            <li v-for="item in batchErrors" :key="item.id || item.url">
              <span class="policy-tag red">{{ item.stage || item.errorCode || '错误' }}</span>
              <span class="ml-2">{{ item.message || item.errorMessage || item.url }}</span>
            </li>
          </ul>
        </details>
      </div>
      <div v-else-if="batchError">
        <p class="stage-msg" role="alert">{{ batchError }}</p>
        <ElButton link type="primary" @click="refreshBatch(false)">重试</ElButton>
      </div>
      <ElSkeleton v-else :rows="4" animated />
      <template #footer>
        <ElButton @click="batchDialog = false">关闭</ElButton>
        <ElButton v-if="batchDetail" @click="openCapturePage(batchDetail.id)">查看抓取内容</ElButton>
      </template>
    </ElDialog>
  </div>
</template>

<script setup lang="ts">
  import { ElMessage, ElMessageBox } from 'element-plus'
  import ArtForm from '@/components/core/forms/art-form/index.vue'
  import {
    fetchSitePipeline,
    fetchSourceBatches,
    fetchSourceOverview,
    fetchBatchPipeline,
    startBatchStage,
    startCrawl,
    stopCrawl,
    stopPipelineJob
  } from '@/api/policy'
  import request from '@/utils/http'

  defineOptions({ name: 'PolicySourceSite' })

  const route = useRoute()
  const router = useRouter()
  const siteCode = computed(() => String(route.params.siteCode || 'bjpolicy'))

  const pipeline = ref<any>({})
  const batches = ref<any[]>([])
  const loading = ref(false)
  const batchLoading = ref(false)
  const policyLoading = ref(false)
  const error = ref('')
  const acting = ref('')
  const activeTab = ref('reports')
  const policies = ref<any[]>([])
  const policyTotal = ref(0)
  const policyOffset = ref(0)
  const policySize = 20
  let pollTimer: any = null

  const crawlDialog = ref(false)
  const crawlForm = reactive<Record<string, any>>({ limit: 1000, batchId: '' })
  const crawlFormItems = computed(() => [
    { label: '目标数量（最新 N 条）', key: 'limit', type: 'number', props: { min: 1, max: 10000, step: 100, style: 'width: 100%' } },
    { label: '批次号（可选，留空自动生成）', key: 'batchId', type: 'input', props: { placeholder: '例如 bj-1000-20261218-01', maxlength: 80 } }
  ])
  const batchDialog = ref(false)
  const selectedRunId = ref<number | null>(null)
  const batchPipeline = ref<any>(null)
  const batchErrors = ref<any[]>([])
  const batchError = ref('')
  let batchPollTimer: ReturnType<typeof setTimeout> | undefined
  let batchRequest = 0

  const site = computed(() => pipeline.value?.site || {})
  const latestBatch = computed(() => pipeline.value?.latestBatch || null)
  const crawling = computed(() => Boolean(pipeline.value?.crawling))
  const activeJob = computed(() => pipeline.value?.activeJob || null)
  const batchDetail = computed(() => batchPipeline.value?.batch || null)
  const isActive = (status?: string) => status === 'PENDING' || status === 'RUNNING'
  const processingStages = computed(() => [
    { key: 'parse' as const, title: '文档解析', action: '开始解析', job: batchPipeline.value?.parse },
    { key: 'vector-index' as const, title: '向量入库', action: '开始向量入库', job: batchPipeline.value?.vector }
  ])
  const canProcessBatch = computed(() => {
    const current = batchDetail.value
    return current && ['SUCCESS', 'PARTIAL', 'STOPPED'].includes(current.status) && current.successCount > 0
      && !crawling.value && !activeJob.value && !processingStages.value.some(({ job }) => isActive(job?.status))
  })

  const statCards = computed(() => [
    {
      label: '政策总量',
      value: formatNum(site.value?.policyCount),
      sub: `抓取批次 ${formatNum(site.value?.batchCount)} 个`,
      icon: 'ri:file-list-3-line'
    },
    {
      label: '已下载附件',
      value: formatNum(site.value?.attachmentCount),
      sub: '站点累计去重',
      icon: 'ri:download-cloud-2-line'
    },
    {
      label: '已解析文档',
      value: formatNum(pipeline.value?.parsedDocuments),
      sub: `待向量化 ${formatNum(pipeline.value?.parsedPendingIndex)} · 片段 ${formatNum(pipeline.value?.chunks)}`,
      icon: 'ri:file-search-line'
    },
    {
      label: '向量数量',
      value: formatNum(pipeline.value?.embeddings),
      sub: `已索引文档 ${formatNum(pipeline.value?.indexedDocuments)} · 附件 ${formatNum(pipeline.value?.attachments)}`,
      icon: 'ri:apps-2-add-line'
    }
  ])

  const crawlPercent = computed(() => {
    const b = batchDetail.value
    if (!b) return 0
    if (b.status === 'SUCCESS') return 100
    const total = Number(b.indexCount || 0)
    if (!total) return 0
    return Math.min(100, Math.round(((Number(b.successCount || 0) + Number(b.failedCount || 0)) / total) * 100))
  })

  const CRAWL_LABELS: Record<string, [string, string]> = {
    PENDING: ['排队中', 'gray'],
    RUNNING: ['抓取中', 'blue'],
    SUCCESS: ['已完成', 'green'],
    PARTIAL: ['部分成功', 'amber'],
    FAILED: ['失败', 'red'],
    STOPPED: ['已停止', 'gray']
  }
  const JOB_LABELS: Record<string, [string, string]> = {
    PENDING: ['排队中', 'gray'],
    RUNNING: ['进行中', 'blue'],
    COMPLETED: ['已完成', 'green'],
    PARTIAL: ['部分失败', 'amber'],
    FAILED: ['失败', 'red'],
    STOPPED: ['已停止', 'gray']
  }
  const STAGE_LABELS: Record<string, string> = {
    INIT: '初始化', ROOT: '入口', INDEX: '索引列表', GUIDE: '抓取详情', FINALIZE: '写入清单', DONE: '完成'
  }
  const crawlLabel = (s?: string) => (s && CRAWL_LABELS[s] ? CRAWL_LABELS[s][0] : s || '未开始')
  const crawlTone = (s?: string) => (s && CRAWL_LABELS[s] ? CRAWL_LABELS[s][1] : 'gray')
  const jobLabel = (s?: string) => (s && JOB_LABELS[s] ? JOB_LABELS[s][0] : '未开始')
  const jobTone = (s?: string) => (s && JOB_LABELS[s] ? JOB_LABELS[s][1] : 'gray')
  const stageLabel = (s?: string) => (s ? STAGE_LABELS[s] || s : '—')
  const changeLabel = (t?: string) => ({ NEW: '新增', CHANGED: '变更', UNCHANGED: '未变' } as any)[t || ''] || t || '—'

  const formatNum = (v: any) => Number(v || 0).toLocaleString('zh-CN')
  const formatTime = (v: any) => {
    if (!v) return '—'
    const d = new Date(v)
    return Number.isNaN(d.getTime()) ? String(v) : d.toLocaleString('zh-CN')
  }
  const jobPercent = (job: any) => {
    if (!job) return 0
    if (job.status === 'COMPLETED') return 100
    const total = Number(job.total || 0)
    if (total <= 0) return 0
    return Math.min(100, Math.round(((Number(job.processed || 0) + Number(job.failed || 0)) / total) * 100))
  }
  const jobDesc = (job: any) => {
    const parts = [`成功 ${formatNum(job.processed)}`, `失败 ${formatNum(job.failed)}`, `总计 ${formatNum(job.total)}`]
    return `${job.stage === 'PARSE' ? '解析' : '向量'}任务：${parts.join(' · ')}（${formatTime(job.finishedAt || job.startedAt || job.createdAt)}）`
  }

  const loadPipeline = async (silent = false) => {
    if (!silent) loading.value = true
    error.value = ''
    try {
      pipeline.value = await fetchSitePipeline(siteCode.value)
    } catch (e: any) {
      if (!silent) error.value = e?.message || '加载站点数据失败'
    } finally {
      if (!silent) loading.value = false
    }
    schedulePoll()
  }

  const loadBatches = async () => {
    batchLoading.value = true
    try {
      const data = await fetchSourceBatches(siteCode.value, { limit: 20, offset: 0 })
      batches.value = data?.items || []
    } catch {
      batches.value = []
    } finally {
      batchLoading.value = false
    }
  }

  const loadPolicies = async (offset = 0) => {
    policyLoading.value = true
    try {
      const data = await fetchSourceOverview(siteCode.value, { policyLimit: policySize, policyOffset: offset })
      policies.value = data?.policies?.items || []
      policyTotal.value = Number(data?.policies?.total || 0)
      policyOffset.value = offset
    } catch {
      policies.value = []
    } finally {
      policyLoading.value = false
    }
  }

  const refreshAll = async () => {
    await Promise.all([loadPipeline(), loadBatches()])
    if (activeTab.value === 'policies') loadPolicies(policyOffset.value)
  }

  const schedulePoll = () => {
    if (pollTimer) clearTimeout(pollTimer)
    if (crawling.value || activeJob.value) {
      pollTimer = setTimeout(async () => {
        await loadPipeline(true)
        await loadBatches()
      }, 3000)
    }
  }

  const onTabChange = (name: any) => {
    if (name === 'policies' && !policies.value.length) loadPolicies(0)
  }

  const onPolicyPage = (page: number) => loadPolicies((page - 1) * policySize)

  const goBack = () => router.push({ name: 'PolicySources' })

  const openCrawlDialog = () => {
    const d = new Date()
    const p = (n: number) => String(n).padStart(2, '0')
    crawlForm.limit = 1000
    crawlForm.batchId = `bj-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`
    crawlDialog.value = true
  }

  const submitCrawl = async () => {
    if (!crawlForm.limit || crawlForm.limit < 1) {
      ElMessage.warning('请输入 1–10000 的目标数量')
      return
    }
    acting.value = 'crawl'
    try {
      await startCrawl({
        siteCode: siteCode.value,
        limit: crawlForm.limit,
        batchId: crawlForm.batchId || undefined as any,
        triggerType: 'MANUAL'
      })
      crawlDialog.value = false
      ElMessage.success('已开始抓取（仅下载原文与附件，不自动解析/向量化）')
      await refreshAll()
    } catch (e: any) {
      ElMessage.error(e?.message || '开始抓取失败')
    } finally {
      acting.value = ''
    }
  }

  const handleBatchStage = async (stage: 'parse' | 'vector-index') => {
    const current = batchDetail.value
    if (!canProcessBatch.value || !current || acting.value) return
    const label = stage === 'parse' ? '开始解析' : '开始向量入库'
    acting.value = stage
    try {
      const action = stage === 'parse'
        ? '解析结束后，成功解析的内容会自动进入向量入库。'
        : '该任务处理当前批次已解析、待入库的内容。'
      const confirmed = await ElMessageBox.confirm(`批次 ${current.batchId}。${action}`, label, { type: 'info' })
        .then(() => true, () => false)
      if (!confirmed || selectedRunId.value !== current.id || !batchDialog.value) return
      await startBatchStage(siteCode.value, current.id, stage)
      ElMessage.success(`已为批次 ${current.batchId} 提交任务`)
      await Promise.all([refreshBatch(false), refreshAll()])
    } catch (error: any) {
      ElMessage.error(error?.message || '提交任务失败')
    } finally {
      acting.value = ''
    }
  }

  const handleStopBatchJob = async (jobId: string) => {
    acting.value = 'stop-batch'
    try {
      await stopPipelineJob(jobId)
      ElMessage.success('已请求停止本批次任务')
      await refreshBatch(false)
    } catch (error: any) {
      ElMessage.error(error?.message || '停止失败')
    } finally {
      acting.value = ''
    }
  }

  const handleStopCrawl = async (runId: number) => {
    acting.value = 'stop'
    try {
      await stopCrawl(runId)
      ElMessage.success('已请求停止抓取')
      await Promise.all([refreshAll(), refreshBatch(false)])
    } catch (e: any) {
      ElMessage.error(e?.message || '停止失败')
    } finally {
      acting.value = ''
    }
  }

  const refreshBatch = async (silent = true) => {
    const runId = selectedRunId.value
    if (!batchDialog.value || runId === null) return
    clearTimeout(batchPollTimer)
    const requestId = ++batchRequest
    const currentRequest = () => requestId === batchRequest && batchDialog.value && selectedRunId.value === runId
    const wasProcessing = processingStages.value.some(({ job }) => isActive(job?.status))
    try {
      const detail = await fetchBatchPipeline(siteCode.value, runId)
      if (!currentRequest()) return
      const wasRunning = isActive(batchDetail.value?.status)
      batchPipeline.value = detail
      batchError.value = ''
      if (wasProcessing && !processingStages.value.some(({ job }) => isActive(job?.status))) {
        void loadBatches()
      }
      if (!silent || (wasRunning && !isActive(detail.batch?.status))) {
        const errors = await request.get<{ items: any[] }>({
          url: '/api/ai/admin/errors', params: { runId, limit: 50, offset: 0 }, showErrorMessage: false
        }).catch(() => null)
        if (currentRequest() && errors) batchErrors.value = errors.items
      }
    } catch {
      if (currentRequest()) batchError.value = '读取批次进度失败，请重试'
    } finally {
      if (currentRequest() && (wasProcessing || isActive(batchDetail.value?.status)
        || processingStages.value.some(({ job }) => isActive(job?.status)))) {
        batchPollTimer = setTimeout(() => void refreshBatch(), 3000)
      }
    }
  }

  const openBatch = (runId: number) => {
    selectedRunId.value = runId
    batchPipeline.value = null
    batchErrors.value = []
    batchError.value = ''
    batchDialog.value = true
    return refreshBatch(false)
  }

  watch(batchDialog, (open) => {
    if (!open) {
      clearTimeout(batchPollTimer)
      batchRequest++
    }
  })

  const openCapturePage = (runId: number) => {
    batchDialog.value = false
    return router.push({ name: 'PolicyCaptureContent', params: { siteCode: siteCode.value, runId } })
  }

  onMounted(async () => {
    await refreshAll()
  })

  onBeforeUnmount(() => {
    if (pollTimer) clearTimeout(pollTimer)
    clearTimeout(batchPollTimer)
    batchRequest++
  })
</script>

<style scoped lang="scss">
  .policy-tag {
    display: inline-flex;
    align-items: center;
    padding: 2px 10px;
    border-radius: 999px;
    font-size: 12px;
    line-height: 1.6;
    background: var(--art-gray-100, #f3f4f6);
    color: var(--art-gray-600, #6b7280);
  }
  .policy-tag.primary { background: rgba(37, 99, 235, 0.1); color: #2563eb; font-weight: 600; }
  .policy-tag.blue { background: #eaf3ff; color: #165dff; }
  .policy-tag.green { background: #ecfdf3; color: #16a34a; }
  .policy-tag.amber { background: #fff7e6; color: #d97706; }
  .policy-tag.red { background: #fef2f2; color: #dc2626; }
  .policy-tag.gray { background: var(--art-gray-100, #f3f4f6); color: var(--art-gray-600, #6b7280); }

  .pipeline-stage {
    padding: 14px 0;
    border-bottom: 1px dashed var(--art-gray-200, #e5e7eb);
  }
  .stage-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    font-size: 14px;
    color: var(--art-gray-900, #1f2937);
  }
  .stage-desc {
    margin: 6px 0 8px;
    font-size: 12px;
    color: var(--art-gray-600, #6b7280);
  }
  .stage-msg {
    margin: 6px 0 8px;
    font-size: 12px;
    color: #b45309;
    word-break: break-all;
  }
  :deep(.el-button + .el-button) { margin-left: 0; }
  .batch-errors ul { list-style: none; padding: 0; margin: 0; max-height: 260px; overflow-y: auto; }
  .batch-errors li {
    padding: 6px 0;
    font-size: 12px;
    color: var(--art-gray-700, #4b5563);
    border-bottom: 1px dashed var(--art-gray-200, #e5e7eb);
    word-break: break-all;
  }
</style>
