<template>
  <div class="policy-runs">
    <!-- 顶部状态栏 -->
    <div class="art-card runs-header px-5 py-4 mb-5">
      <div class="flex flex-wrap items-start justify-between gap-4">
        <div class="min-w-0">
          <div class="flex flex-wrap items-center gap-2">
            <h3 class="m-0 text-lg font-semibold text-g-900">运行与模型</h3>
            <ElTag :type="runs.metricsAvailable === false ? 'danger' : 'success'" size="small" effect="light" round>
              {{ runs.metricsAvailable === false ? '指标不可用' : '指标正常' }}
            </ElTag>
            <ElTag v-if="alerts.length" type="warning" size="small" effect="light" round>
              {{ alerts.length }} 条告警
            </ElTag>
            <ElTag v-else type="success" size="small" effect="plain" round>运行平稳</ElTag>
          </div>
          <p class="mt-1.5 mb-0 text-xs text-g-600">
            累计指标来自 Redis；当前并发/排队与 Hikari 连接池为实时快照。
            <span v-if="runs.collectedAt">统计时间：{{ formatTime(runs.collectedAt) }}</span>
          </p>
        </div>
        <div class="flex items-center gap-3">
          <span class="runs-live">
            <i class="runs-live-dot"></i>实时
          </span>
          <ElButton size="small" :loading="loading" @click="load">刷新</ElButton>
        </div>
      </div>
      <p v-if="runs.scopeNote" class="runs-note mt-3 mb-0">{{ runs.scopeNote }}</p>
    </div>

    <!-- 核心指标卡 -->
    <ElRow :gutter="20">
      <ElCol v-for="card in primaryCards" :key="card.label" :xs="24" :sm="12" :lg="6">
        <div class="art-card runs-kpi relative flex flex-col justify-center h-35 px-5 mb-5 max-sm:mb-4" :class="`tone-${card.tone}`">
          <span class="text-sm text-g-700">{{ card.label }}</span>
          <div class="mt-2 text-[26px] font-medium leading-tight text-g-900">{{ card.value }}</div>
          <div class="mt-1 truncate text-xs text-g-600" :title="card.sub">{{ card.sub }}</div>
          <div class="runs-kpi-icon flex-cc" :class="card.tone">
            <ArtSvgIcon :icon="card.icon" class="text-xl" />
          </div>
        </div>
      </ElCol>
    </ElRow>

    <!-- 实时运行态势 / Hikari / 告警 -->
    <ElRow :gutter="20">
      <ElCol :xs="24" :lg="10">
        <div class="art-card runs-panel p-5 mb-5">
          <div class="runs-panel-head">
            <div>
              <h4 class="runs-panel-title">实时运行态势</h4>
              <p class="runs-panel-sub">全局并发名额、排队位置与等待耗时</p>
            </div>
            <ElTag size="small" effect="plain" round>实时</ElTag>
          </div>

          <div class="runs-meter">
            <div class="runs-meter-head">
              <span>全局并发</span>
              <strong>{{ formatNum(runtime.activeRuns) }} <small>/ {{ formatNum(runtime.maxConcurrentRuns) }}</small></strong>
            </div>
            <ElProgress :percentage="percent(runtime.activeRuns, runtime.maxConcurrentRuns)" :show-text="false" :stroke-width="8" color="#2563eb" />
            <p class="runs-meter-tip">同时运行的快速回答、深度思考与写作任务共用该名额</p>
          </div>

          <div class="runs-meter">
            <div class="runs-meter-head">
              <span>等待队列</span>
              <strong>{{ formatNum(runtime.queuedRuns) }} <small>/ {{ formatNum(runtime.maxQueuedRuns) }}</small></strong>
            </div>
            <ElProgress :percentage="percent(runtime.queuedRuns, runtime.maxQueuedRuns)" :show-text="false" :stroke-width="8" color="#d97706" />
            <p class="runs-meter-tip">超出并发名额的请求按 FIFO 排队，单个请求最长等待 120 秒</p>
          </div>

          <div class="runs-wait-grid">
            <div class="runs-wait-item">
              <span>平均等待</span>
              <strong>{{ formatDuration(runs.queueWaitAvgMs) }}</strong>
            </div>
            <div class="runs-wait-item">
              <span>P50 等待</span>
              <strong>{{ formatDuration(runs.queueWaitP50Ms) }}</strong>
            </div>
            <div class="runs-wait-item">
              <span>P95 等待</span>
              <strong>{{ formatDuration(runs.queueWaitP95Ms) }}</strong>
            </div>
            <div class="runs-wait-item">
              <span>排队样本</span>
              <strong>{{ formatNum(runs.queueRuns) }}</strong>
            </div>
          </div>
        </div>
      </ElCol>

      <ElCol :xs="24" :lg="7">
        <div class="art-card runs-panel p-5 mb-5">
          <div class="runs-panel-head">
            <div>
              <h4 class="runs-panel-title">Hikari 连接池</h4>
              <p class="runs-panel-sub">检索 SQL 使用的数据库连接实时占用</p>
            </div>
            <ElTag v-if="hikari.available" size="small" effect="plain" round>{{ formatNum(hikari.totalConnections) }} 条连接</ElTag>
            <ElTag v-else size="small" type="danger" effect="plain" round>不可用</ElTag>
          </div>

          <template v-if="hikari.available">
            <div class="runs-meter">
              <div class="runs-meter-head">
                <span>活跃连接</span>
                <strong>{{ formatNum(hikari.activeConnections) }} <small>/ {{ formatNum(hikari.maxPoolSize) }}</small></strong>
              </div>
              <ElProgress :percentage="percent(hikari.activeConnections, hikari.maxPoolSize)" :show-text="false" :stroke-width="8" color="#16a34a" />
              <p class="runs-meter-tip">活跃连接高且等待线程增加时，需要关注连接池容量</p>
            </div>
            <div class="runs-wait-grid runs-wait-grid-3">
              <div class="runs-wait-item">
                <span>空闲连接</span>
                <strong>{{ formatNum(hikari.idleConnections) }}</strong>
              </div>
              <div class="runs-wait-item">
                <span>连接总数</span>
                <strong>{{ formatNum(hikari.totalConnections) }}</strong>
              </div>
              <div class="runs-wait-item" :class="{ 'is-warn': Number(hikari.threadsAwaitingConnection || 0) > 0 }">
                <span>等待线程</span>
                <strong>{{ formatNum(hikari.threadsAwaitingConnection) }}</strong>
              </div>
            </div>
          </template>
          <ElEmpty v-else :image-size="56" description="连接池信息不可用" />

          <p class="runs-meter-tip runs-pool-note">
            最大连接数 {{ formatNum(hikari.maxPoolSize) }}；连接中断次数结合失败计数与 Hikari 日志观察
          </p>
        </div>
      </ElCol>

      <ElCol :xs="24" :lg="7">
        <div class="art-card runs-panel p-5 mb-5">
          <div class="runs-panel-head">
            <div>
              <h4 class="runs-panel-title">运行告警</h4>
              <p class="runs-panel-sub">并发、队列、连接池与超时异常提示</p>
            </div>
            <ElTag :type="alerts.length ? 'warning' : 'success'" size="small" effect="light" round>
              {{ alerts.length ? `${alerts.length} 条` : '无告警' }}
            </ElTag>
          </div>

          <div v-if="alerts.length" class="runs-alert-list">
            <ElAlert
              v-for="alert in alerts"
              :key="alert.code + alert.message"
              :type="alert.level === 'WARN' ? 'warning' : 'info'"
              :title="alert.message"
              :closable="false"
              show-icon
            />
          </div>
          <div v-else class="runs-ok">
            <div class="runs-ok-icon"><ArtSvgIcon icon="ri:checkbox-circle-line" /></div>
            <div>
              <strong>当前运行状态正常</strong>
              <p>暂无并发满载、队列积压、Hikari 等待或超时失败告警</p>
            </div>
          </div>
        </div>
      </ElCol>
    </ElRow>

    <!-- 分布分析 -->
    <div class="runs-section-head">
      <div>
        <h4 class="runs-section-title">运行分布</h4>
        <p class="runs-section-sub">累计调用、拒绝原因、超时分类与接口分布</p>
      </div>
    </div>

    <ElRow :gutter="20">
      <ElCol v-for="block in blocks" :key="block.key" :xs="24" :md="12" :xl="8">
        <div class="art-card runs-dist p-5 mb-5">
          <div class="runs-panel-head">
            <div class="flex items-center gap-2 min-w-0">
              <span class="runs-dist-icon" :class="block.tone">
                <ArtSvgIcon :icon="block.icon" />
              </span>
              <div class="min-w-0">
                <h4 class="runs-panel-title">{{ block.title }}</h4>
                <p class="runs-panel-sub">{{ block.sub }}</p>
              </div>
            </div>
            <ElTag size="small" effect="plain" round>{{ formatNum(block.total) }}</ElTag>
          </div>

          <div v-if="block.items.length" class="runs-dist-list">
            <div v-for="item in block.items" :key="item.name" class="runs-dist-row">
              <div class="runs-dist-row-head">
                <span class="runs-dist-name" :title="item.name">{{ item.label }}</span>
                <span class="runs-dist-count">{{ formatNum(item.count) }}</span>
              </div>
              <ElProgress :percentage="percent(item.count, block.total)" :show-text="false" :stroke-width="5" :color="block.color" />
            </div>
          </div>
          <ElEmpty v-else :image-size="48" description="暂无记录" />
        </div>
      </ElCol>
    </ElRow>
  </div>
</template>

<script setup lang="ts">
  import { ElMessage } from 'element-plus'
  import { fetchAdminRuns } from '@/api/policy'

  defineOptions({ name: 'PolicyRuns' })

  const runs = ref<any>({})
  const loading = ref(false)
  const runtime = computed(() => runs.value.runtime || {})
  const hikari = computed(() => runtime.value.hikari || {})
  const alerts = computed(() => runs.value.alerts || [])

  const primaryCards = computed(() => [
    {
      label: '累计运行',
      value: formatNum(runs.value.total),
      sub: `完成 ${formatNum(runs.value.completed)} · 失败 ${formatNum(runs.value.failed)} · 取消 ${formatNum(runs.value.cancelled)}`,
      icon: 'ri:pulse-line',
      tone: 'blue'
    },
    {
      label: '成功率',
      value: runs.value.successRate == null ? '—' : `${runs.value.successRate}%`,
      sub: `被拒绝 ${formatNum(runs.value.rejected)} 次`,
      icon: 'ri:checkbox-circle-line',
      tone: 'green'
    },
    {
      label: '平均耗时',
      value: formatDuration(runs.value.avgDurationMs),
      sub: `累计输出 ${formatNum(runs.value.outputChars)} 字符`,
      icon: 'ri:timer-line',
      tone: 'violet'
    },
    {
      label: '当前并发',
      value: `${formatNum(runtime.value.activeRuns)} / ${formatNum(runtime.value.maxConcurrentRuns)}`,
      sub: '全局生成名额（实时）',
      icon: 'ri:cpu-line',
      tone: 'amber'
    }
  ])

  const MODE_LABELS: Record<string, string> = {
    qa: '快速回答',
    research: '深度思考',
    writing: '公文写作'
  }
  const STATUS_LABELS: Record<string, string> = {
    COMPLETED: '完成',
    FAILED: '失败',
    CANCELLED: '已取消',
    TIMED_OUT: '超时',
    INCOMPLETE: '超时不完整',
    REJECTED: '被拦截'
  }
  const REJECT_LABELS: Record<string, string> = {
    RATE_LIMITED: '公网频率限流',
    QUEUE_FULL: '排队已满',
    QUEUE_TIMEOUT: '排队超时',
    QUEUE_EXPIRED: '排队失效',
    CONVERSATION_BUSY: '会话正在处理',
    CAPACITY_REACHED: '线程池拒绝',
    RUNTIME_UNAVAILABLE: '运行控制不可用',
    MODEL_QUOTA_EXHAUSTED: '模型共享额度耗尽',
    MODEL_RATE_LIMITED: '模型短期限流',
    MODEL_AUTH_FAILED: '模型配置异常'
  }
  const FAILURE_LABELS: Record<string, string> = {
    sql_timeout: 'SQL 查询超时',
    embedding_timeout: 'Embedding 超时',
    tool_timeout: '工具执行超时',
    db_connection_broken: '数据库连接中断',
    model_quota_exhausted: '模型共享额度耗尽',
    model_rate_limited: '模型短期限流',
    model_auth_failed: '模型配置/鉴权异常'
  }
  const ENDPOINT_LABELS: Record<string, string> = {
    '/ai/policy_app/chat/sse': '快速回答',
    '/ai/research/chat': '深度思考',
    '/ai/writing/chat/sse': '公文写作'
  }
  const TOOL_LABELS: Record<string, string> = {
    search_knowledge: '知识库检索',
    read_document_chunk: '读取原文',
    web_search: '联网搜索',
    web_fetch: '网页抓取'
  }

  const blocks = computed(() => [
    makeBlock('models', '模型调用', '按回答模型统计累计调用', 'ri:magic-line', 'blue', '#2563eb', runs.value.models, {}),
    makeBlock('modes', '对话模式', '快速回答 / 深度思考 / 公文写作', 'ri:chat-3-line', 'violet', '#7c3aed', runs.value.modes, MODE_LABELS),
    makeBlock('statuses', '运行终态', '回答运行完成情况', 'ri:bar-chart-box-line', 'green', '#16a34a', runs.value.statuses, STATUS_LABELS),
    makeBlock('rejects', '拒绝请求', '准入阶段被拒绝的原因', 'ri:forbid-2-line', 'amber', '#d97706', runs.value.rejects, REJECT_LABELS),
    makeBlock('failures', '超时 / 失败分类', 'SQL、Embedding、工具与连接类失败', 'ri:error-warning-line', 'red', '#dc2626', runs.value.failures, FAILURE_LABELS),
    makeBlock('toolFailures', '工具失败', '深度思考工具步骤失败分布', 'ri:tools-line', 'amber', '#ea580c', runs.value.toolFailures, TOOL_LABELS),
    makeBlock('endpoints', '接口调用', '三个 SSE 生成入口累计调用', 'ri:route-line', 'blue', '#0284c7', runs.value.endpoints, ENDPOINT_LABELS)
  ])

  function makeBlock(key: string, title: string, sub: string, icon: string, tone: string, color: string,
                     raw: any[], labels: Record<string, string>) {
    const items = (Array.isArray(raw) ? raw : [])
      .map((item: any) => ({
        name: String(item?.name ?? ''),
        label: labels[String(item?.name ?? '')] || String(item?.name ?? '未知'),
        count: Number(item?.count || 0)
      }))
      .sort((a: any, b: any) => b.count - a.count)
    return {
      key, title, sub, icon, tone, color, items,
      total: items.reduce((sum: number, item: any) => sum + item.count, 0)
    }
  }

  const formatNum = (v: any) => {
    const n = Number(v || 0)
    return Number.isFinite(n) ? n.toLocaleString('zh-CN') : '0'
  }
  const percent = (part: any, total: any) => {
    const t = Number(total || 0)
    if (!Number.isFinite(t) || t <= 0) return 0
    return Math.max(0, Math.min(100, Math.round((Number(part || 0) / t) * 100)))
  }
  const formatDuration = (v: any) => {
    const n = Number(v || 0)
    if (!Number.isFinite(n) || n <= 0) return '—'
    if (n < 1000) return `${Math.round(n)} ms`
    if (n < 60000) return `${(n / 1000).toFixed(1)} s`
    return `${(n / 60000).toFixed(1)} min`
  }
  const formatTime = (v: any) => {
    if (!v) return '—'
    const d = new Date(v)
    return Number.isNaN(d.getTime()) ? String(v) : d.toLocaleString('zh-CN')
  }

  const load = async () => {
    loading.value = true
    try {
      const d = await fetchAdminRuns()
      runs.value = d?.runs || {}
    } catch (e: any) {
      ElMessage.error(e?.message || '加载运行指标失败')
    } finally {
      loading.value = false
    }
  }

  onMounted(load)
</script>

<style scoped lang="scss">
  .policy-runs {
    --runs-blue: #2563eb;
    --runs-green: #16a34a;
    --runs-amber: #d97706;
    --runs-red: #dc2626;
    --runs-violet: #7c3aed;
  }
  .runs-header {
    background-image: linear-gradient(120deg, color-mix(in srgb, var(--runs-blue) 7%, transparent), transparent 55%);
  }
  .runs-live {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    padding: 4px 10px;
    border-radius: 999px;
    background: color-mix(in srgb, var(--runs-green) 10%, transparent);
    color: var(--runs-green);
    font-size: 12px;
    white-space: nowrap;
  }
  .runs-live-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--runs-green);
    box-shadow: 0 0 0 3px color-mix(in srgb, var(--runs-green) 18%, transparent);
  }
  .runs-note {
    padding-top: 10px;
    border-top: 1px dashed var(--art-gray-200, #eef0f4);
    color: var(--art-gray-500, #9ca3af);
    font-size: 12px;
    line-height: 1.6;
  }
  .runs-kpi {
    overflow: hidden;
  }
  .runs-kpi::before {
    content: '';
    position: absolute;
    inset: 0 0 auto 0;
    height: 3px;
    background: var(--kpi-color, var(--runs-blue));
    opacity: 0.85;
  }
  .runs-kpi .runs-kpi-icon {
    position: absolute;
    top: 0;
    bottom: 0;
    right: 18px;
    margin: auto;
    width: 46px;
    height: 46px;
    border-radius: 12px;
    font-size: 20px;
  }
  .runs-kpi.tone-blue .runs-kpi-icon,
  .runs-kpi-icon.blue {
    color: var(--runs-blue);
    background: color-mix(in srgb, var(--runs-blue) 10%, transparent);
  }
  .runs-kpi.tone-green .runs-kpi-icon,
  .runs-kpi-icon.green {
    color: var(--runs-green);
    background: color-mix(in srgb, var(--runs-green) 10%, transparent);
  }
  .runs-kpi.tone-violet .runs-kpi-icon,
  .runs-kpi-icon.violet {
    color: var(--runs-violet);
    background: color-mix(in srgb, var(--runs-violet) 10%, transparent);
  }
  .runs-kpi.tone-amber .runs-kpi-icon,
  .runs-kpi-icon.amber {
    color: var(--runs-amber);
    background: color-mix(in srgb, var(--runs-amber) 12%, transparent);
  }
  .runs-kpi.tone-blue { --kpi-color: var(--runs-blue); }
  .runs-kpi.tone-green { --kpi-color: var(--runs-green); }
  .runs-kpi.tone-violet { --kpi-color: var(--runs-violet); }
  .runs-kpi.tone-amber { --kpi-color: var(--runs-amber); }
  .runs-panel {
    min-height: 100%;
  }
  .runs-panel-head {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 14px;
  }
  .runs-panel-title {
    margin: 0;
    color: var(--art-gray-900, #1f2937);
    font-size: 15px;
    font-weight: 600;
    line-height: 1.4;
  }
  .runs-panel-sub {
    margin: 3px 0 0;
    color: var(--art-gray-600, #6b7280);
    font-size: 12px;
    line-height: 1.5;
  }
  .runs-meter + .runs-meter {
    margin-top: 16px;
  }
  .runs-meter-head {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 10px;
    margin-bottom: 6px;
    color: var(--art-gray-700, #4b5563);
    font-size: 13px;
  }
  .runs-meter-head strong {
    color: var(--art-gray-900, #1f2937);
    font-size: 18px;
    font-weight: 600;
  }
  .runs-meter-head small {
    color: var(--art-gray-500, #9ca3af);
    font-size: 12px;
    font-weight: 400;
  }
  .runs-meter-tip {
    margin: 6px 0 0;
    color: var(--art-gray-500, #9ca3af);
    font-size: 12px;
    line-height: 1.5;
  }
  .runs-wait-grid {
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    gap: 8px;
    margin-top: 18px;
  }
  .runs-wait-grid-3 {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
  .runs-wait-item {
    display: flex;
    flex-direction: column;
    gap: 4px;
    padding: 10px 12px;
    border: 1px solid var(--art-card-border, rgba(0, 0, 0, 0.08));
    border-radius: 10px;
    background: var(--art-gray-50, #f9fafb);
  }
  .runs-wait-item span {
    color: var(--art-gray-500, #9ca3af);
    font-size: 11px;
  }
  .runs-wait-item strong {
    color: var(--art-gray-900, #1f2937);
    font-size: 15px;
    font-weight: 600;
  }
  .runs-wait-item.is-warn {
    border-color: color-mix(in srgb, var(--runs-amber) 45%, transparent);
    background: color-mix(in srgb, var(--runs-amber) 8%, transparent);
  }
  .runs-wait-item.is-warn strong {
    color: var(--runs-amber);
  }
  .runs-pool-note {
    margin-top: 14px;
    padding-top: 10px;
    border-top: 1px dashed var(--art-gray-200, #eef0f4);
  }
  .runs-alert-list {
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  .runs-ok {
    display: flex;
    align-items: flex-start;
    gap: 12px;
    padding: 16px;
    border: 1px solid color-mix(in srgb, var(--runs-green) 24%, transparent);
    border-radius: 12px;
    background: color-mix(in srgb, var(--runs-green) 7%, transparent);
  }
  .runs-ok-icon {
    display: flex;
    align-items: center;
    justify-content: center;
    width: 34px;
    height: 34px;
    flex: 0 0 34px;
    border-radius: 10px;
    color: var(--runs-green);
    background: color-mix(in srgb, var(--runs-green) 14%, transparent);
    font-size: 18px;
  }
  .runs-ok strong {
    color: var(--art-gray-900, #1f2937);
    font-size: 14px;
  }
  .runs-ok p {
    margin: 4px 0 0;
    color: var(--art-gray-600, #6b7280);
    font-size: 12px;
    line-height: 1.5;
  }
  .runs-section-head {
    display: flex;
    align-items: flex-end;
    justify-content: space-between;
    margin: 2px 0 14px;
  }
  .runs-section-title {
    margin: 0;
    color: var(--art-gray-900, #1f2937);
    font-size: 16px;
    font-weight: 600;
  }
  .runs-section-sub {
    margin: 3px 0 0;
    color: var(--art-gray-600, #6b7280);
    font-size: 12px;
  }
  .runs-dist-icon {
    display: flex;
    align-items: center;
    justify-content: center;
    width: 32px;
    height: 32px;
    flex: 0 0 32px;
    border-radius: 9px;
    font-size: 16px;
  }
  .runs-dist-icon.blue { color: var(--runs-blue); background: color-mix(in srgb, var(--runs-blue) 10%, transparent); }
  .runs-dist-icon.green { color: var(--runs-green); background: color-mix(in srgb, var(--runs-green) 10%, transparent); }
  .runs-dist-icon.amber { color: var(--runs-amber); background: color-mix(in srgb, var(--runs-amber) 12%, transparent); }
  .runs-dist-icon.red { color: var(--runs-red); background: color-mix(in srgb, var(--runs-red) 10%, transparent); }
  .runs-dist-icon.violet { color: var(--runs-violet); background: color-mix(in srgb, var(--runs-violet) 10%, transparent); }
  .runs-dist-list {
    display: flex;
    flex-direction: column;
    gap: 12px;
    min-height: 60px;
  }
  .runs-dist-row-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    margin-bottom: 4px;
    font-size: 13px;
  }
  .runs-dist-name {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--art-gray-700, #4b5563);
  }
  .runs-dist-count {
    flex-shrink: 0;
    color: var(--art-gray-900, #1f2937);
    font-weight: 600;
  }
  @media (max-width: 640px) {
    .runs-wait-grid {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
    .runs-wait-grid-3 {
      grid-template-columns: repeat(3, minmax(0, 1fr));
    }
  }
</style>
