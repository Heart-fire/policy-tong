<template>
  <div class="policy-mcp">
    <div class="grid grid-cols-2 gap-4 mb-4 sm:grid-cols-4">
      <div class="art-card p-4">
        <div class="text-xs text-g-600">外部 MCP 服务</div>
        <div class="mt-1 text-2xl font-semibold text-g-900">{{ stats.total }}</div>
      </div>
      <div class="art-card p-4">
        <div class="text-xs text-g-600">目录可用</div>
        <div class="mt-1 text-2xl font-semibold text-g-900">{{ stats.usable }}</div>
      </div>
      <div class="art-card p-4">
        <div class="text-xs text-g-600">已同步工具</div>
        <div class="mt-1 text-2xl font-semibold text-g-900">{{ stats.tools }}</div>
      </div>
      <div class="art-card p-4">
        <div class="text-xs text-g-600">需审批工具</div>
        <div class="mt-1 text-2xl font-semibold text-g-900">{{ stats.approvals }}</div>
      </div>
    </div>

    <div class="art-card p-5">
      <div class="flex flex-wrap items-center justify-between gap-3 mb-3">
        <div>
          <div class="font-medium text-g-900">外部工具（MCP 客户端管理）</div>
          <div class="mt-1 text-xs text-g-600">
            接入 Streamable HTTP / SSE 外部 MCP 服务。Agent 只看到网关工具 mcp_load_tools 和各服务使用说明，需要时再按需加载工具定义，不整库注入上下文。
          </div>
        </div>
        <div class="flex items-center gap-2">
          <ElInput v-model="keyword" placeholder="搜索服务名称 / URL / 工具" clearable style="width: 220px" />
          <ElButton :loading="loading" @click="load">刷新</ElButton>
          <ElButton type="primary" @click="openCreate">新增 MCP 服务</ElButton>
        </div>
      </div>

      <ElTable :data="filteredServices" v-loading="loading" stripe style="width: 100%">
        <ElTableColumn label="服务" min-width="220">
          <template #default="{ row }">
            <div class="font-medium text-g-900 truncate" :title="row.name">{{ row.name }}</div>
            <div class="text-xs text-g-600 truncate" :title="row.url">{{ row.url }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn label="连接方式" width="170">
          <template #default="{ row }">
            <div class="flex flex-col gap-1">
              <ElTag size="small" effect="plain">{{ transportLabel(row.transport) }}</ElTag>
              <ElTag size="small" type="info" effect="plain">{{ authLabel(row) }}</ElTag>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn label="目录状态" width="130">
          <template #default="{ row }">
            <ElTag v-if="!row.enabled" size="small" type="info">已停用</ElTag>
            <ElTag v-else-if="row.catalogUsable" size="small" type="success">可用</ElTag>
            <ElTag v-else-if="row.stale" size="small" type="danger">{{ row.toolsFetchedAt ? '已过期' : '待同步' }}</ElTag>
            <ElTag v-else size="small" type="warning">无工具</ElTag>
          </template>
        </ElTableColumn>
        <ElTableColumn label="可用工具" width="110">
          <template #default="{ row }">
            <span class="font-medium text-g-900">{{ availableToolCount(row) }}</span>
            <span class="text-g-600"> / {{ row.tools?.length || 0 }}</span>
          </template>
        </ElTableColumn>
        <ElTableColumn label="使用说明" min-width="180">
          <template #default="{ row }">
            <span class="text-xs text-g-600 line-clamp-2" :title="row.usageInstructions || ''">
              {{ row.usageInstructions || '—' }}
            </span>
          </template>
        </ElTableColumn>
        <ElTableColumn label="最近同步" width="160">
          <template #default="{ row }">{{ formatTime(row.toolsFetchedAt) }}</template>
        </ElTableColumn>
        <ElTableColumn label="操作" width="220" fixed="right">
          <template #default="{ row }">
            <ElButton type="primary" link @click="openDetail(row)">详情</ElButton>
            <ElButton type="primary" link :loading="busyKey === `sync:${row.id}`" @click="syncService(row)">同步</ElButton>
            <ElButton type="primary" link @click="openEdit(row)">编辑</ElButton>
            <ElButton type="danger" link @click="removeService(row)">删除</ElButton>
          </template>
        </ElTableColumn>
      </ElTable>

      <div v-if="!loading && filteredServices.length === 0" class="py-10 text-center text-sm text-g-600">
        暂无外部 MCP 服务，点击「新增 MCP 服务」接入第一个工具服务。
      </div>
    </div>

    <ElDialog
      v-model="dialogVisible"
      :title="dialogMode === 'create' ? '新增 MCP 服务' : '编辑 MCP 服务'"
      width="min(640px, 94vw)"
      append-to-body
      destroy-on-close
    >
      <ElForm label-position="left" label-width="110px">
        <ElFormItem label="服务名称" required>
          <ElInput v-model="form.name" maxlength="80" placeholder="如 amap-maps（Agent 按此名称选择服务）" />
        </ElFormItem>
        <ElFormItem label="用途描述">
          <ElInput v-model="form.description" maxlength="500" placeholder="可选，简短说明服务用途" />
        </ElFormItem>
        <ElFormItem label="传输方式" required>
          <ElSelect v-model="form.transport" style="width: 100%">
            <ElOption label="Streamable HTTP（推荐）" value="STREAMABLE_HTTP" />
            <ElOption label="SSE（旧版）" value="SSE" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem label="服务 URL" required>
          <ElInput v-model="form.url" placeholder="https://mcp.example.com/mcp" />
        </ElFormItem>
        <ElFormItem label="认证方式">
          <ElSelect v-model="form.authType" style="width: 100%">
            <ElOption label="无认证" value="NONE" />
            <ElOption label="Bearer 令牌" value="BEARER" />
            <ElOption label="自定义 Header" value="HEADER" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem v-if="form.authType === 'HEADER'" label="Header 名称">
          <ElInput v-model="form.authHeaderName" placeholder="默认 X-API-Key" />
        </ElFormItem>
        <ElFormItem v-if="form.authType !== 'NONE'" label="凭据">
          <ElInput
            v-model="form.authSecret"
            type="password"
            show-password
            :placeholder="dialogMode === 'edit' && editingHasSecret ? '留空沿用已保存凭据' : '令牌或 Header 值'"
          />
        </ElFormItem>
        <ElFormItem label="超时 / 重试">
          <div class="flex w-full items-center gap-2">
            <ElInputNumber v-model="form.timeoutMs" :min="1000" :max="120000" :step="1000" controls-position="right" />
            <span class="text-xs text-g-600">毫秒</span>
            <ElInputNumber v-model="form.retryCount" :min="0" :max="3" controls-position="right" style="width: 120px" />
            <span class="text-xs text-g-600">次</span>
          </div>
        </ElFormItem>
        <ElFormItem label="启用">
          <ElSwitch v-model="form.enabled" />
        </ElFormItem>
        <ElFormItem label="使用说明">
          <ElInput
            v-model="form.usageInstructions"
            type="textarea"
            :rows="3"
            maxlength="4000"
            show-word-limit
            placeholder="告诉 Agent 该服务适合什么场景、什么情况下不要用（刷新目录不会覆盖本说明）"
          />
        </ElFormItem>
        <ElFormItem label="保存后">
          <ElCheckbox v-model="form.syncAfterSave">立即同步工具目录</ElCheckbox>
        </ElFormItem>
      </ElForm>
      <template #footer>
        <ElButton :disabled="saving" @click="dialogVisible = false">取消</ElButton>
        <ElButton type="primary" :loading="saving" @click="submit">保存</ElButton>
      </template>
    </ElDialog>

    <ElDrawer v-model="drawerVisible" :title="`MCP 服务：${detail?.name || ''}`" size="720px" append-to-body>
      <template v-if="detail">
        <div class="flex flex-wrap items-center gap-2 mb-3">
          <ElTag size="small" effect="plain">{{ transportLabel(detail.transport) }}</ElTag>
          <ElTag size="small" type="info" effect="plain">{{ authLabel(detail) }}</ElTag>
          <ElTag v-if="detail.catalogUsable" size="small" type="success">目录可用</ElTag>
          <ElTag v-else-if="detail.stale" size="small" type="danger">目录已过期，需重新同步</ElTag>
          <ElTag v-else size="small" type="warning">尚未同步工具</ElTag>
          <span class="text-xs text-g-600">{{ detail.url }}</span>
          <div class="ml-auto flex items-center gap-2">
            <ElButton size="small" :loading="busyKey === `test:${detail.id}`" @click="testService(detail)">测试连接</ElButton>
            <ElButton size="small" type="primary" :loading="busyKey === `sync:${detail.id}`" @click="syncService(detail)">同步工具目录</ElButton>
          </div>
        </div>

        <ElAlert
          v-if="detail.lastError"
          :title="detail.lastError"
          type="warning"
          :closable="false"
          show-icon
          class="mb-3"
        />

        <div class="mb-4">
          <div class="mb-1 text-sm font-medium text-g-900">使用说明（供 Agent 选择服务时读取）</div>
          <ElInput
            v-model="usageDraft"
            type="textarea"
            :rows="3"
            maxlength="4000"
            show-word-limit
            placeholder="说明服务用途、适用场景和关键约束"
          />
          <div class="mt-2 flex justify-end">
            <ElButton size="small" type="primary" :loading="busyKey === `usage:${detail.id}`" @click="saveUsage">保存使用说明</ElButton>
          </div>
        </div>

        <ElTabs v-model="drawerTab">
          <ElTabPane :label="`工具清单（${detail.tools?.length || 0}）`" name="tools">
            <ElTable :data="detail.tools || []" stripe size="small" style="width: 100%">
              <ElTableColumn type="expand">
                <template #default="{ row }">
                  <pre class="m-0 overflow-auto rounded bg-g-100 p-2 text-xs">{{ JSON.stringify(row.inputSchema || {}, null, 2) }}</pre>
                </template>
              </ElTableColumn>
              <ElTableColumn label="工具名" min-width="150">
                <template #default="{ row }">
                  <div class="font-medium text-g-900">{{ row.name }}</div>
                  <div v-if="row.title" class="text-xs text-g-600">{{ row.title }}</div>
                </template>
              </ElTableColumn>
              <ElTableColumn label="描述" min-width="220">
                <template #default="{ row }">
                  <span class="text-xs text-g-600 line-clamp-2" :title="row.description || ''">{{ row.description || '—' }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn label="启用" width="76">
                <template #default="{ row }">
                  <ElSwitch
                    :model-value="row.enabled"
                    :loading="busyKey === `tool:${detail.id}:${row.name}`"
                    @change="(val: any) => changeToolSetting(row, 'enabled', Boolean(val))"
                  />
                </template>
              </ElTableColumn>
              <ElTableColumn label="需审批" width="86">
                <template #default="{ row }">
                  <ElSwitch
                    :model-value="row.requireApproval"
                    :loading="busyKey === `tool:${detail.id}:${row.name}`"
                    @change="(val: any) => changeToolSetting(row, 'requireApproval', Boolean(val))"
                  />
                </template>
              </ElTableColumn>
            </ElTable>
            <div v-if="!(detail.tools || []).length" class="py-6 text-center text-xs text-g-600">
              还没有工具目录，点击「同步工具目录」从上游拉取 tools/list。
            </div>
          </ElTabPane>
          <ElTabPane :label="`调用记录（${logs.length}）`" name="logs">
            <div class="mb-2 flex justify-end">
              <ElButton size="small" @click="loadLogs(detail.id)">刷新记录</ElButton>
            </div>
            <ElTable :data="logs" stripe size="small" style="width: 100%">
              <ElTableColumn label="时间" width="160">
                <template #default="{ row }">{{ formatTime(row.calledAt) }}</template>
              </ElTableColumn>
              <ElTableColumn label="工具" min-width="120" prop="toolName" />
              <ElTableColumn label="结果" width="76">
                <template #default="{ row }">
                  <ElTag size="small" :type="row.success ? 'success' : 'danger'">{{ row.success ? '成功' : '失败' }}</ElTag>
                </template>
              </ElTableColumn>
              <ElTableColumn label="耗时" width="80">
                <template #default="{ row }">{{ row.durationMs }} ms</template>
              </ElTableColumn>
              <ElTableColumn label="错误" min-width="160">
                <template #default="{ row }">
                  <span class="text-xs text-g-600 line-clamp-2" :title="row.error || ''">{{ row.error || '—' }}</span>
                </template>
              </ElTableColumn>
            </ElTable>
            <div v-if="logs.length === 0" class="py-6 text-center text-xs text-g-600">暂无调用记录</div>
          </ElTabPane>
        </ElTabs>
      </template>
    </ElDrawer>
  </div>
</template>

<script setup lang="ts">
  import { ElMessage, ElMessageBox } from 'element-plus'
  import {
    createMcpService,
    deleteMcpService,
    fetchMcpCallLogs,
    fetchMcpServices,
    refreshMcpService,
    testMcpService,
    updateMcpService,
    updateMcpToolSetting,
    updateMcpUsage
  } from '@/api/policy'

  defineOptions({ name: 'PolicyMcp' })

  const loading = ref(false)
  const saving = ref(false)
  const busyKey = ref('')
  const services = ref<any[]>([])
  const keyword = ref('')

  const filteredServices = computed(() => {
    const kw = keyword.value.trim().toLowerCase()
    if (!kw) return services.value
    return services.value.filter((s) => {
      const haystack = [s.name, s.url, s.description, s.usageInstructions, ...(s.tools || []).map((t: any) => t.name)]
        .join(' ')
        .toLowerCase()
      return haystack.includes(kw)
    })
  })

  const stats = computed(() => {
    let usable = 0
    let tools = 0
    let approvals = 0
    for (const s of services.value) {
      if (s.catalogUsable) usable++
      tools += s.tools?.length || 0
      approvals += (s.tools || []).filter((t: any) => t.requireApproval).length
    }
    return { total: services.value.length, usable, tools, approvals }
  })

  const availableToolCount = (row: any) =>
    (row.tools || []).filter((t: any) => t.enabled && !t.requireApproval).length

  const transportLabel = (t: string) => (t === 'SSE' ? 'SSE' : 'Streamable HTTP')
  const authLabel = (row: any) => {
    if (row.authType === 'BEARER') return 'Bearer'
    if (row.authType === 'HEADER') return row.authHeaderName || '自定义 Header'
    return '无认证'
  }
  function formatTime(v: any) {
    if (!v) return '—'
    const d = new Date(v)
    return Number.isNaN(d.getTime()) ? String(v) : d.toLocaleString('zh-CN')
  }

  const load = async () => {
    loading.value = true
    try {
      const data = await fetchMcpServices()
      services.value = Array.isArray(data) ? data : []
      syncDetailFromList()
    } catch {
      // 错误提示由请求层统一处理
    } finally {
      loading.value = false
    }
  }

  const dialogVisible = ref(false)
  const dialogMode = ref<'create' | 'edit'>('create')
  const editingId = ref('')
  const editingHasSecret = ref(false)
  const form = reactive({
    name: '',
    description: '',
    transport: 'STREAMABLE_HTTP',
    url: '',
    authType: 'NONE',
    authHeaderName: '',
    authSecret: '',
    timeoutMs: 15000,
    retryCount: 0,
    enabled: true,
    usageInstructions: '',
    syncAfterSave: true
  })

  const openCreate = () => {
    dialogMode.value = 'create'
    editingId.value = ''
    editingHasSecret.value = false
    Object.assign(form, {
      name: '',
      description: '',
      transport: 'STREAMABLE_HTTP',
      url: '',
      authType: 'NONE',
      authHeaderName: '',
      authSecret: '',
      timeoutMs: 15000,
      retryCount: 0,
      enabled: true,
      usageInstructions: '',
      syncAfterSave: true
    })
    dialogVisible.value = true
  }

  const openEdit = (row: any) => {
    dialogMode.value = 'edit'
    editingId.value = row.id
    editingHasSecret.value = Boolean(row.hasSecret)
    Object.assign(form, {
      name: row.name || '',
      description: row.description || '',
      transport: row.transport || 'STREAMABLE_HTTP',
      url: row.url || '',
      authType: row.authType || 'NONE',
      authHeaderName: row.authHeaderName || '',
      authSecret: '',
      timeoutMs: row.timeoutMs || 15000,
      retryCount: row.retryCount || 0,
      enabled: row.enabled !== false,
      usageInstructions: row.usageInstructions || '',
      syncAfterSave: true
    })
    dialogVisible.value = true
  }

  const submit = async () => {
    if (!form.name.trim()) return ElMessage.warning('请输入服务名称')
    if (!/^https?:\/\//i.test(form.url.trim())) return ElMessage.warning('服务 URL 需以 http:// 或 https:// 开头')
    if (form.authType !== 'NONE' && !form.authSecret && !(dialogMode.value === 'edit' && editingHasSecret)) {
      return ElMessage.warning('请填写认证凭据')
    }
    saving.value = true
    try {
      const payload = {
        name: form.name.trim(),
        description: form.description.trim(),
        transport: form.transport,
        url: form.url.trim(),
        authType: form.authType,
        authHeaderName: form.authType === 'HEADER' ? form.authHeaderName.trim() : '',
        authSecret: form.authSecret,
        timeoutMs: form.timeoutMs,
        retryCount: form.retryCount,
        enabled: form.enabled,
        usageInstructions: form.usageInstructions
      }
      const saved =
        dialogMode.value === 'create'
          ? await createMcpService(payload)
          : await updateMcpService(editingId.value, payload)
      dialogVisible.value = false
      if (form.syncAfterSave && saved?.id) {
        try {
          await refreshMcpService(saved.id)
          ElMessage.success('服务已保存，工具目录同步完成')
        } catch {
          ElMessage.warning('服务已保存，但工具目录同步失败，请检查连接后重试')
        }
      } else {
        ElMessage.success('服务已保存')
      }
      await load()
    } catch {
      // 请求层已提示错误
    } finally {
      saving.value = false
    }
  }

  const removeService = async (row: any) => {
    try {
      await ElMessageBox.confirm(`确定删除 MCP 服务「${row.name}」吗？相关工具设置与连接将一并移除。`, '删除确认', {
        type: 'warning'
      })
    } catch {
      return
    }
    busyKey.value = `delete:${row.id}`
    try {
      await deleteMcpService(row.id)
      ElMessage.success('已删除')
      if (detail.value?.id === row.id) drawerVisible.value = false
      await load()
    } catch {
      // 已提示
    } finally {
      busyKey.value = ''
    }
  }

  const syncService = async (row: any) => {
    busyKey.value = `sync:${row.id}`
    try {
      const updated = await refreshMcpService(row.id)
      ElMessage.success(`工具目录同步完成，共 ${updated?.tools?.length || 0} 个工具`)
      await load()
      if (detail.value?.id === row.id && updated) detail.value = updated
    } catch {
      await load()
    } finally {
      busyKey.value = ''
    }
  }

  const testService = async (row: any) => {
    busyKey.value = `test:${row.id}`
    try {
      const result = await testMcpService(row.id)
      const name = result?.serverInfo?.name || 'MCP 服务'
      const version = result?.serverInfo?.version ? ` v${result.serverInfo.version}` : ''
      ElMessage.success(`连接成功：${name}${version}，发现 ${result?.toolCount ?? 0} 个工具`)
    } catch {
      // 已提示
    } finally {
      busyKey.value = ''
    }
  }

  const drawerVisible = ref(false)
  const drawerTab = ref('tools')
  const detail = ref<any>(null)
  const usageDraft = ref('')
  const logs = ref<any[]>([])

  const syncDetailFromList = () => {
    if (!detail.value) return
    const latest = services.value.find((s) => s.id === detail.value.id)
    if (latest) detail.value = latest
  }

  const openDetail = async (row: any) => {
    detail.value = row
    usageDraft.value = row.usageInstructions || ''
    logs.value = []
    drawerTab.value = 'tools'
    drawerVisible.value = true
    await loadLogs(row.id)
  }

  const loadLogs = async (id: string) => {
    try {
      const result = await fetchMcpCallLogs(id, 50)
      logs.value = Array.isArray(result?.items) ? result.items : []
    } catch {
      logs.value = []
    }
  }

  const saveUsage = async () => {
    if (!detail.value) return
    busyKey.value = `usage:${detail.value.id}`
    try {
      const updated = await updateMcpUsage(detail.value.id, usageDraft.value)
      detail.value = updated
      ElMessage.success('使用说明已保存')
      await load()
    } catch {
      // 已提示
    } finally {
      busyKey.value = ''
    }
  }

  const changeToolSetting = async (tool: any, field: 'enabled' | 'requireApproval', value: boolean) => {
    if (!detail.value) return
    const key = `tool:${detail.value.id}:${tool.name}`
    busyKey.value = key
    try {
      const updated = await updateMcpToolSetting(detail.value.id, { toolName: tool.name, [field]: value })
      detail.value = updated
      await load()
      ElMessage.success(value ? (field === 'enabled' ? '已启用该工具' : '已设为需人工审批') : field === 'enabled' ? '已停用该工具' : '已取消审批要求')
    } catch {
      // 失败时保持原状态
    } finally {
      busyKey.value = ''
    }
  }

  onMounted(load)
</script>

<style scoped lang="scss">
  .policy-mcp {
    :deep(.line-clamp-2) {
      display: -webkit-box;
      overflow: hidden;
      -webkit-line-clamp: 2;
      -webkit-box-orient: vertical;
    }
  }
</style>
