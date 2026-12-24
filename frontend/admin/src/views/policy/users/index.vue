<template>
  <div class="policy-users">
    <!-- 顶部状态栏 -->
    <div class="art-card users-header px-5 py-4 mb-5">
      <div class="flex flex-wrap items-start justify-between gap-4">
        <div class="min-w-0">
          <div class="flex flex-wrap items-center gap-2">
            <h3 class="m-0 text-lg font-semibold text-g-900">用户与审计</h3>
            <ElTag type="info" size="small" effect="light" round>注册用户 {{ formatNum(users.length) }}</ElTag>
            <ElTag type="success" size="small" effect="light" round>审计事件 {{ formatNum(events.length) }}</ElTag>
          </div>
          <p class="mt-1.5 mb-0 text-xs text-g-600">
            查看账号角色、对话与业务数据归属，以及最近的注册、登录、限流和退出审计记录。
            <span v-if="lastLoadedAt">更新时间：{{ formatTime(lastLoadedAt) }}</span>
          </p>
        </div>
        <div class="flex items-center gap-3">
          <span class="users-live"><i class="users-live-dot"></i>只读视图</span>
          <ElButton size="small" :loading="loading" @click="load">刷新</ElButton>
        </div>
      </div>
    </div>

    <!-- 核心指标卡 -->
    <ElRow :gutter="20">
      <ElCol v-for="card in summaryCards" :key="card.label" :xs="24" :sm="12" :lg="6">
        <div class="art-card users-kpi relative flex flex-col justify-center h-35 px-5 mb-5 max-sm:mb-4" :class="`tone-${card.tone}`">
          <span class="text-sm text-g-700">{{ card.label }}</span>
          <div class="mt-2 text-[26px] font-medium leading-tight text-g-900">{{ card.value }}</div>
          <div class="mt-1 truncate text-xs text-g-600" :title="card.sub">{{ card.sub }}</div>
          <div class="users-kpi-icon flex-cc" :class="card.tone">
            <ArtSvgIcon :icon="card.icon" class="text-xl" />
          </div>
        </div>
      </ElCol>
    </ElRow>

    <!-- 注册用户 -->
    <div class="art-card users-panel p-5 mb-5">
      <div class="users-panel-head">
        <div>
          <div class="flex flex-wrap items-center gap-2">
            <h4 class="users-panel-title">注册用户</h4>
            <ElTag size="small" effect="plain" round>显示 {{ formatNum(filteredUsers.length) }} / {{ formatNum(users.length) }}</ElTag>
          </div>
          <p class="users-panel-sub">账号角色与对话、收藏、反馈等业务数据归属</p>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <ElInput
            v-model="userKeyword"
            clearable
            placeholder="搜索用户名 / 显示名称"
            class="users-filter-input"
          >
            <template #prefix><ArtSvgIcon icon="ri:search-line" /></template>
          </ElInput>
          <ElSelect v-model="roleFilter" clearable placeholder="全部角色" class="users-filter-select">
            <ElOption label="管理员" value="ADMIN" />
            <ElOption label="普通用户" value="USER" />
          </ElSelect>
        </div>
      </div>

      <ElTable :data="filteredUsers" v-loading="loading" stripe style="width: 100%">
        <ElTableColumn label="用户" min-width="220">
          <template #default="{ row }">
            <div class="user-cell">
              <ElAvatar :size="34" class="user-avatar" :class="{ 'is-admin': row.role === 'ADMIN' }">
                {{ initialOf(row) }}
              </ElAvatar>
              <div class="min-w-0">
                <div class="user-name">{{ row.displayName || row.username || '—' }}</div>
                <div class="user-account">@{{ row.username || '—' }}</div>
              </div>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn label="角色" width="110" align="center">
          <template #default="{ row }">
            <ElTag size="small" effect="light" round :type="row.role === 'ADMIN' ? 'danger' : 'info'">
              {{ row.role === 'ADMIN' ? '管理员' : '普通用户' }}
            </ElTag>
          </template>
        </ElTableColumn>
        <ElTableColumn label="会话" width="90" align="right">
          <template #default="{ row }"><span class="user-num">{{ formatNum(row.conversations) }}</span></template>
        </ElTableColumn>
        <ElTableColumn label="消息" width="90" align="right">
          <template #default="{ row }"><span class="user-num">{{ formatNum(row.messages) }}</span></template>
        </ElTableColumn>
        <ElTableColumn label="收藏" width="90" align="right">
          <template #default="{ row }"><span class="user-num">{{ formatNum(row.favorites) }}</span></template>
        </ElTableColumn>
        <ElTableColumn label="反馈" width="90" align="right">
          <template #default="{ row }"><span class="user-num">{{ formatNum(row.feedback) }}</span></template>
        </ElTableColumn>
        <ElTableColumn label="注册时间" min-width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </ElTableColumn>
        <template #empty>
          <ElEmpty :image-size="64" :description="users.length ? '没有匹配的用户' : '暂无用户数据'" />
        </template>
      </ElTable>
    </div>

    <!-- 认证审计事件 -->
    <div class="art-card users-panel p-5">
      <div class="users-panel-head">
        <div>
          <div class="flex flex-wrap items-center gap-2">
            <h4 class="users-panel-title">认证审计事件</h4>
            <ElTag size="small" effect="plain" round>显示 {{ formatNum(filteredEvents.length) }} / {{ formatNum(events.length) }}</ElTag>
          </div>
          <p class="users-panel-sub">注册、登录成功/失败、限流与退出记录（最近 100 条）</p>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <ElInput
            v-model="eventKeyword"
            clearable
            placeholder="搜索账号 / IP / 详情"
            class="users-filter-input"
          >
            <template #prefix><ArtSvgIcon icon="ri:search-line" /></template>
          </ElInput>
          <ElSelect v-model="eventFilter" clearable placeholder="全部事件" class="users-filter-select">
            <ElOption v-for="option in eventOptions" :key="option.value" :label="option.label" :value="option.value" />
          </ElSelect>
        </div>
      </div>

      <ElTable :data="filteredEvents" v-loading="loading" stripe max-height="620" style="width: 100%">
        <ElTableColumn label="时间" width="180">
          <template #default="{ row }"><span class="user-time">{{ formatTime(row.createdAt) }}</span></template>
        </ElTableColumn>
        <ElTableColumn label="事件" width="132">
          <template #default="{ row }">
            <ElTag size="small" effect="light" round :type="eventMeta(row.eventType).type">
              {{ eventMeta(row.eventType).label }}
            </ElTag>
          </template>
        </ElTableColumn>
        <ElTableColumn label="账号" min-width="130">
          <template #default="{ row }">{{ row.username || '—' }}</template>
        </ElTableColumn>
        <ElTableColumn label="IP" min-width="140">
          <template #default="{ row }"><span class="user-ip">{{ row.ip || '—' }}</span></template>
        </ElTableColumn>
        <ElTableColumn label="详情" min-width="220" show-overflow-tooltip>
          <template #default="{ row }"><span class="user-detail">{{ row.detail || '—' }}</span></template>
        </ElTableColumn>
        <template #empty>
          <ElEmpty :image-size="64" :description="events.length ? '没有匹配的审计事件' : '暂无认证审计事件'" />
        </template>
      </ElTable>
    </div>
  </div>
</template>

<script setup lang="ts">
  import { ElMessage } from 'element-plus'
  import { fetchAdminAuthEvents, fetchAdminUsers } from '@/api/policy'

  defineOptions({ name: 'PolicyUsers' })

  const users = ref<any[]>([])
  const events = ref<any[]>([])
  const loading = ref(false)
  const lastLoadedAt = ref('')
  const userKeyword = ref('')
  const roleFilter = ref('')
  const eventKeyword = ref('')
  const eventFilter = ref('')

  const EVENT_META: Record<string, { label: string; type: string }> = {
    REGISTER: { label: '注册', type: 'info' },
    REGISTER_DISABLED: { label: '注册关闭', type: 'warning' },
    LOGIN_SUCCESS: { label: '登录成功', type: 'success' },
    LOGIN_FAILED: { label: '登录失败', type: 'danger' },
    LOGIN_BLOCKED: { label: '登录限流', type: 'warning' },
    LOGOUT: { label: '退出登录', type: 'info' }
  }

  const eventMeta = (type: any) => {
    const key = String(type || '')
    return EVENT_META[key] || { label: key || '未知事件', type: 'info' }
  }

  const eventOptions = computed(() =>
    [...new Set(events.value.map((event: any) => String(event?.eventType || '')).filter(Boolean))]
      .map((value) => ({ value, label: eventMeta(value).label }))
  )

  const stats = computed(() => {
    const admins = users.value.filter((user: any) => user?.role === 'ADMIN').length
    const total = users.value.length
    return {
      admins,
      ordinary: total - admins,
      conversations: sum(users.value, 'conversations'),
      messages: sum(users.value, 'messages'),
      favorites: sum(users.value, 'favorites'),
      feedback: sum(users.value, 'feedback')
    }
  })

  const summaryCards = computed(() => {
    const latestEvent = events.value[0]
    const s = stats.value
    return [
      {
        label: '注册用户',
        value: formatNum(users.value.length),
        sub: `管理员 ${formatNum(s.admins)} · 普通用户 ${formatNum(s.ordinary)}`,
        icon: 'ri:contacts-line',
        tone: 'blue'
      },
      {
        label: '累计会话',
        value: formatNum(s.conversations),
        sub: `累计消息 ${formatNum(s.messages)} 条`,
        icon: 'ri:chat-3-line',
        tone: 'green'
      },
      {
        label: '收藏与反馈',
        value: formatNum(s.favorites),
        sub: `收藏集 ${formatNum(s.favorites)} 个 · 反馈 ${formatNum(s.feedback)} 条`,
        icon: 'ri:message-3-line',
        tone: 'violet'
      },
      {
        label: '认证审计事件',
        value: formatNum(events.value.length),
        sub: latestEvent
          ? `最近 ${eventMeta(latestEvent.eventType).label} · ${formatTime(latestEvent.createdAt)}`
          : '暂无认证事件',
        icon: 'ri:shield-check-line',
        tone: 'amber'
      }
    ]
  })

  const filteredUsers = computed(() => {
    const keyword = userKeyword.value.trim().toLowerCase()
    return users.value.filter((user: any) => {
      if (roleFilter.value && String(user?.role || '') !== roleFilter.value) return false
      if (!keyword) return true
      return [user?.username, user?.displayName, user?.role]
        .some((value) => String(value || '').toLowerCase().includes(keyword))
    })
  })

  const filteredEvents = computed(() => {
    const keyword = eventKeyword.value.trim().toLowerCase()
    return events.value.filter((event: any) => {
      if (eventFilter.value && String(event?.eventType || '') !== eventFilter.value) return false
      if (!keyword) return true
      return [event?.username, event?.ip, event?.detail, event?.eventType, eventMeta(event?.eventType).label]
        .some((value) => String(value || '').toLowerCase().includes(keyword))
    })
  })

  function sum(list: any[], key: string) {
    return list.reduce((total, item) => total + Number(item?.[key] || 0), 0)
  }
  function formatNum(value: any) {
    const n = Number(value || 0)
    return Number.isFinite(n) ? n.toLocaleString('zh-CN') : '0'
  }
  function formatTime(value: any) {
    if (!value) return '—'
    const d = new Date(value)
    return Number.isNaN(d.getTime()) ? String(value) : d.toLocaleString('zh-CN')
  }
  function initialOf(row: any) {
    const text = String(row?.displayName || row?.username || '?').trim()
    return text ? text.charAt(0).toUpperCase() : '?'
  }

  const load = async () => {
    loading.value = true
    try {
      const [u, e] = await Promise.all([fetchAdminUsers(), fetchAdminAuthEvents(100)])
      users.value = u?.users || []
      events.value = e?.events || []
      lastLoadedAt.value = new Date().toISOString()
    } catch (err: any) {
      ElMessage.error(err?.message || '加载用户与审计失败')
    } finally {
      loading.value = false
    }
  }

  onMounted(load)
</script>

<style scoped lang="scss">
  .policy-users {
    --users-blue: #2563eb;
    --users-green: #16a34a;
    --users-amber: #d97706;
    --users-violet: #7c3aed;
  }
  .users-header {
    background-image: linear-gradient(120deg, color-mix(in srgb, var(--users-blue) 7%, transparent), transparent 55%);
  }
  .users-live {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    padding: 4px 10px;
    border-radius: 999px;
    background: color-mix(in srgb, var(--users-blue) 10%, transparent);
    color: var(--users-blue);
    font-size: 12px;
    white-space: nowrap;
  }
  .users-live-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--users-blue);
    box-shadow: 0 0 0 3px color-mix(in srgb, var(--users-blue) 18%, transparent);
  }
  .users-kpi {
    overflow: hidden;
  }
  .users-kpi::before {
    content: '';
    position: absolute;
    inset: 0 0 auto 0;
    height: 3px;
    background: var(--kpi-color, var(--users-blue));
    opacity: 0.85;
  }
  .users-kpi .users-kpi-icon {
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
  .users-kpi.tone-blue { --kpi-color: var(--users-blue); }
  .users-kpi.tone-green { --kpi-color: var(--users-green); }
  .users-kpi.tone-violet { --kpi-color: var(--users-violet); }
  .users-kpi.tone-amber { --kpi-color: var(--users-amber); }
  .users-kpi-icon.blue { color: var(--users-blue); background: color-mix(in srgb, var(--users-blue) 10%, transparent); }
  .users-kpi-icon.green { color: var(--users-green); background: color-mix(in srgb, var(--users-green) 10%, transparent); }
  .users-kpi-icon.violet { color: var(--users-violet); background: color-mix(in srgb, var(--users-violet) 10%, transparent); }
  .users-kpi-icon.amber { color: var(--users-amber); background: color-mix(in srgb, var(--users-amber) 12%, transparent); }
  .users-panel {
    overflow: hidden;
  }
  .users-panel-head {
    display: flex;
    flex-wrap: wrap;
    align-items: flex-start;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 16px;
  }
  .users-panel-title {
    margin: 0;
    color: var(--art-gray-900, #1f2937);
    font-size: 15px;
    font-weight: 600;
    line-height: 1.4;
  }
  .users-panel-sub {
    margin: 3px 0 0;
    color: var(--art-gray-600, #6b7280);
    font-size: 12px;
    line-height: 1.5;
  }
  .users-filter-input {
    width: 220px;
  }
  .users-filter-select {
    width: 132px;
  }
  .user-cell {
    display: flex;
    align-items: center;
    gap: 10px;
    min-width: 0;
  }
  .user-avatar {
    flex: 0 0 34px;
    background: color-mix(in srgb, var(--users-blue) 12%, transparent);
    color: var(--users-blue);
    font-size: 13px;
    font-weight: 600;
  }
  .user-avatar.is-admin {
    background: color-mix(in srgb, #dc2626 12%, transparent);
    color: #dc2626;
  }
  .user-name {
    overflow: hidden;
    color: var(--art-gray-900, #1f2937);
    font-size: 13px;
    font-weight: 600;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .user-account {
    overflow: hidden;
    color: var(--art-gray-500, #9ca3af);
    font-size: 12px;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .user-num {
    color: var(--art-gray-900, #1f2937);
    font-weight: 600;
    font-variant-numeric: tabular-nums;
  }
  .user-time {
    color: var(--art-gray-700, #4b5563);
    font-size: 12px;
    white-space: nowrap;
  }
  .user-ip {
    color: var(--art-gray-700, #4b5563);
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    font-size: 12px;
  }
  .user-detail {
    color: var(--art-gray-600, #6b7280);
    font-size: 12px;
  }
  @media (max-width: 640px) {
    .users-filter-input {
      width: 100%;
    }
    .users-filter-select {
      width: 100%;
    }
  }
</style>
