<template>
  <main class="capture-page">
    <div class="mb-4 flex flex-wrap items-start justify-between gap-3">
      <div class="min-w-0">
        <ElButton link type="primary" @click="goBack">{{ reading ? '返回抓取列表' : '返回站点详情' }}</ElButton>
        <h2 class="mb-1 mt-2 break-words text-xl font-semibold text-g-900">
          {{ reading ? '抓取正文' : '抓取内容' }}
        </h2>
        <p v-if="batch" class="m-0 break-all text-xs text-g-600">
          {{ batch.siteName || siteCode }} · {{ batch.batchId }}
        </p>
      </div>
      <div v-if="batch && !reading" class="flex flex-wrap items-center gap-2 text-xs text-g-600">
        <ElTag type="info" effect="plain">已下载附件 {{ batch.stats?.attachment?.success ?? 0 }} 个</ElTag>
      </div>
    </div>

    <div v-if="batchError" class="art-card p-5">
      <p role="alert" class="m-0 text-sm text-g-700">{{ batchError }}</p>
      <ElButton v-if="validBatch" link type="primary" class="mt-2" @click="batchReload++">重试</ElButton>
    </div>
    <ElSkeleton v-else-if="!batch" :rows="6" animated class="art-card p-5" />
    <CaptureReader v-else-if="reading" :key="guideId" :guide-id="guideId" :run-id="runId" :site-code="siteCode" />
    <section v-else class="art-card p-4" aria-label="本批抓取记录">
      <div class="capture-toolbar">
        <div class="capture-filters" role="group" aria-label="本批变更状态及数量">
          <button
            v-for="filter in changeFilters"
            :key="filter.label"
            type="button"
            class="capture-filter"
            :aria-pressed="changeType === filter.value"
            @click="goToFilters(keyword, filter.value)"
          >
            <span>{{ filter.label }}</span>
            <strong>{{ filter.count.toLocaleString() }}</strong>
          </button>
        </div>
        <form class="capture-search" role="search" @submit.prevent="goToFilters(keywordDraft.trim(), changeType)">
          <ElInput
            v-model="keywordDraft"
            aria-label="按标题或文号搜索"
            placeholder="搜索标题或文号"
            clearable
            @clear="goToFilters('', changeType)"
          />
          <ElButton type="primary" native-type="submit">搜索</ElButton>
        </form>
      </div>
      <p v-if="!listLoading && !listError && hasFilters" class="mb-3 mt-0 text-xs text-g-600" aria-live="polite">
        匹配 {{ total.toLocaleString() }} 条
        <ElButton link type="primary" @click="resetFilters">清除筛选</ElButton>
      </p>
      <div v-if="listError" class="px-1 pb-3">
        <p role="alert" class="m-0 text-sm text-g-700">{{ listError }}</p>
        <ElButton link type="primary" class="mt-1" @click="listReload++">重试</ElButton>
      </div>
      <ElTable
        v-else
        v-loading="listLoading"
        :data="items"
        :empty-text="listLoading ? '正在加载' : hasFilters ? '没有匹配的抓取记录' : '本批次暂无抓取内容'"
        row-key="id"
        stripe
      >
        <ElTableColumn label="标题" min-width="290">
          <template #default="{ row }">
            <RouterLink class="capture-title text-theme" :to="contentLocation(row.id)">{{ row.title || '（无标题）' }}</RouterLink>
          </template>
        </ElTableColumn>
        <ElTableColumn prop="documentNo" label="文号" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">{{ row.documentNo || '—' }}</template>
        </ElTableColumn>
        <ElTableColumn label="发布日期" width="120">
          <template #default="{ row }">{{ row.publishTime || '—' }}</template>
        </ElTableColumn>
        <ElTableColumn label="变更" width="90">
          <template #default="{ row }">{{ changeLabels[row.changeType] || '—' }}</template>
        </ElTableColumn>
      </ElTable>
      <div v-if="total" class="capture-pagination">
        <ElPagination
          layout="total, prev, pager, next, jumper"
          :pager-count="5"
          :total="total"
          :page-size="pageSize"
          :current-page="page"
          :disabled="listLoading"
          @current-change="goToPage"
        />
      </div>
    </section>
  </main>
</template>

<script setup lang="ts">
  import { fetchBatchGuides, type CaptureChangeType, type CaptureGuideRow } from '@/api/policy'
  import request from '@/utils/http'
  import CaptureReader from './CaptureReader.vue'

  defineOptions({ name: 'PolicyCaptureContent' })

  interface CaptureBatch {
    batchId: string
    successCount: number
    siteName?: string
    stats?: {
      guide?: { total: number; new: number; changed: number; unchanged: number }
      attachment?: { success: number }
    }
  }

  const route = useRoute()
  const router = useRouter()
  const siteCode = computed(() => String(route.params.siteCode ?? ''))
  const runId = computed(() => Number(route.params.runId))
  const validBatch = computed(() => Boolean(siteCode.value) && Number.isSafeInteger(runId.value) && runId.value > 0)
  const reading = computed(() => Boolean(route.params.guideId))
  const guideId = computed(() => Number(route.params.guideId))
  const page = computed(() => {
    const requested = Number(route.query.page)
    return Number.isSafeInteger(requested) && requested > 0 ? requested : 1
  })
  const pageSize = 20
  const batch = ref<CaptureBatch | null>(null)
  const batchError = ref('')
  const batchReload = ref(0)
  const listReload = ref(0)
  const listError = ref('')
  const listLoading = ref(false)
  const items = ref<CaptureGuideRow[]>([])
  const total = ref(0)
  const changeLabels: Record<string, string> = { NEW: '新增', CHANGED: '变更', UNCHANGED: '未变' }
  const keyword = computed(() => typeof route.query.keyword === 'string' ? route.query.keyword.trim() : '')
  const changeType = computed<CaptureChangeType | undefined>(() => {
    const value = route.query.changeType
    return value === 'NEW' || value === 'CHANGED' || value === 'UNCHANGED' ? value : undefined
  })
  const keywordDraft = ref(keyword.value)
  const hasFilters = computed(() => Boolean(keyword.value || changeType.value))
  const changeFilters = computed(() => {
    const stats = batch.value?.stats?.guide
    return [
      { label: '全部', value: undefined, count: stats?.total ?? batch.value?.successCount ?? 0 },
      { label: '新增', value: 'NEW', count: stats?.new ?? 0 },
      { label: '变更', value: 'CHANGED', count: stats?.changed ?? 0 },
      { label: '未变', value: 'UNCHANGED', count: stats?.unchanged ?? 0 }
    ] as const
  })

  function contentLocation(id?: number, pageNumber = page.value, filters = {
    keyword: keyword.value,
    changeType: changeType.value
  }) {
    return {
      name: id === undefined ? 'PolicyCaptureContent' : 'PolicyCaptureReader',
      params: { siteCode: siteCode.value, runId: runId.value, ...(id === undefined ? {} : { guideId: id }) },
      query: {
        page: pageNumber > 1 ? String(pageNumber) : undefined,
        keyword: filters.keyword || undefined,
        changeType: filters.changeType
      }
    }
  }

  function goBack() {
    return reading.value
      ? router.replace(contentLocation())
      : router.push({ name: 'PolicySourceSite', params: { siteCode: siteCode.value } })
  }

  function goToPage(nextPage: number) {
    if (nextPage !== page.value && !listLoading.value) return router.push(contentLocation(undefined, nextPage))
  }

  function goToFilters(term: string, status?: CaptureChangeType) {
    keywordDraft.value = term
    return router.push(contentLocation(undefined, 1, { keyword: term, changeType: status }))
  }

  function resetFilters() {
    return goToFilters('')
  }

  watch(keyword, (term) => { keywordDraft.value = term })

  watch([siteCode, runId, batchReload], async ([site, id], _, onCleanup) => {
    batch.value = null
    batchError.value = ''
    total.value = 0
    if (!validBatch.value) {
      batchError.value = '批次编号无效'
      return
    }
    const controller = new AbortController()
    const { signal } = controller
    onCleanup(() => controller.abort())
    try {
      const result = await request.get<CaptureBatch>({
        url: `/api/ai/admin/sources/${encodeURIComponent(site)}/batches/${id}`,
        signal,
        showErrorMessage: false
      })
      if (!signal.aborted) batch.value = result
    } catch {
      if (!signal.aborted) batchError.value = '读取批次信息失败，请重试'
    }
  }, { immediate: true })

  watch([batch, reading, page, keyword, changeType, listReload], async (
    [current, isReading, currentPage, term, status], _, onCleanup
  ) => {
    if (!current || isReading) {
      listLoading.value = false
      return
    }
    const controller = new AbortController()
    onCleanup(() => controller.abort())
    listLoading.value = true
    listError.value = ''
    items.value = []
    try {
      const offset = Math.min((currentPage - 1) * pageSize, 2_147_483_647)
      const result = await fetchBatchGuides({
        site: siteCode.value,
        runId: runId.value,
        limit: pageSize,
        offset,
        keyword: term || undefined,
        changeType: status
      }, controller.signal)
      if (controller.signal.aborted) return
      const lastPage = Math.max(1, Math.ceil(result.total / pageSize))
      if (currentPage > lastPage) {
        await router.replace(contentLocation(undefined, lastPage))
        return
      }
      total.value = result.total
      items.value = result.items
    } catch {
      if (!controller.signal.aborted) listError.value = '读取本批抓取列表失败，请重试'
    } finally {
      if (!controller.signal.aborted) listLoading.value = false
    }
  }, { immediate: true })
</script>

<style scoped>
  .capture-toolbar,
  .capture-filters,
  .capture-search {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  .capture-toolbar {
    flex-wrap: wrap;
    justify-content: space-between;
    gap: 12px 20px;
    margin-bottom: 12px;
  }

  .capture-filters {
    flex-wrap: wrap;
  }

  .capture-search {
    flex: 0 1 330px;
  }

  .capture-filter {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    padding: 6px 10px;
    border: 1px solid var(--el-border-color);
    border-radius: 6px;
    color: var(--el-text-color-primary);
    font-size: 13px;
    cursor: pointer;
  }

  .capture-filter:hover,
  .capture-filter[aria-pressed='true'] {
    border-color: var(--el-color-primary-light-5);
    background: var(--el-color-primary-light-9);
    color: var(--el-color-primary);
  }

  .capture-filter:focus-visible {
    outline: 2px solid var(--el-color-primary);
    outline-offset: 2px;
  }

  .capture-title {
    display: inline-block;
    padding-block: 4px;
    overflow-wrap: anywhere;
    text-decoration: none;
  }

  .capture-title:hover {
    text-decoration: underline;
  }

  .capture-pagination {
    display: flex;
    justify-content: flex-end;
    margin-top: 16px;
    overflow-x: auto;
  }
</style>
