<template>
  <div class="kb-page">
    <div class="kb-breadcrumb">
      <span>知识库</span>
      <span class="sep">›</span>
      <strong>{{ activeKb ? activeKb.name : '—' }}</strong>
      <span class="sep">/</span>
      <span>{{ tabLabel }}</span>
    </div>

    <div class="kb-workspace">
      <aside class="kb-side-panel">
        <div class="side-head">
          <h2>知识库</h2>
          <button type="button" class="side-add" title="新建知识库" @click="openCreate">＋ 新建</button>
        </div>
        <div v-if="loadingKbs" class="side-empty">加载中…</div>
        <div v-else class="kb-list">
          <button
            v-for="kb in kbs"
            :key="kb.id"
            type="button"
            class="kb-list-item"
            :class="{ active: kb.id === activeKbId }"
            @click="selectKb(kb.id)"
          >
            <span class="kb-dot" :class="{ private: kb.visibility !== 'PUBLIC' }"></span>
            <span class="kb-list-name">{{ kb.name }}</span>
            <span class="kb-list-count">{{ kb.documentCount }}</span>
          </button>
          <button v-if="!kbs.length" type="button" class="kb-list-item" @click="openCreate">
            <span class="kb-list-name">新建知识库</span>
          </button>
        </div>

        <div class="side-divider"></div>
        <div class="side-head">
          <h2>问答范围</h2>
          <button v-if="selectedIds.length" type="button" class="tiny-link" @click="clearSelection">重置</button>
        </div>
        <div v-if="selectedIds.length" class="scope-chips">
          <span v-for="id in selectedIds" :key="id" class="scope-chip">
            {{ kbName(id) }}
            <button type="button" aria-label="移出问答范围" @click="toggleScope(id)">×</button>
          </span>
        </div>
        <p v-else class="scope-hint">未选择时默认查询公开政策库</p>

        <div class="side-account">
          <template v-if="user">
            <div class="avatar">{{ (user.displayName || user.username || 'U').slice(0, 1).toUpperCase() }}</div>
            <div class="account-info">
              <strong>{{ user.displayName || user.username }}</strong>
              <span>{{ roleLabel(user.role) }}</span>
            </div>
          </template>
          <template v-else>
            <div class="avatar guest">?</div>
            <div class="account-info">
              <strong>游客</strong>
              <router-link to="/" class="login-link">登录后可管理</router-link>
            </div>
          </template>
        </div>
      </aside>

      <main class="kb-main">
        <div v-if="error" class="alert error" role="alert">{{ error }}</div>
        <div v-if="notice" class="alert notice" role="status">{{ notice }}</div>

        <div v-if="!activeKb && !loadingKbs" class="blank-state">暂无可访问的知识库</div>

        <template v-else-if="activeKb">
          <section class="kb-head-panel">
            <div class="kb-head-info">
              <div class="kb-title-line">
                <h1>{{ activeKb.name }}</h1>
                <span class="tag" :class="activeKb.visibility === 'PUBLIC' ? 'tag-public' : 'tag-private'">
                  {{ activeKb.visibility === 'PUBLIC' ? '公开' : '私有' }}
                </span>
                <span v-if="activeKb.isDefault" class="tag tag-default">默认政策库</span>
                <span class="tag tag-role">{{ roleLabel(activeKb.role) }}</span>
              </div>
              <p class="kb-desc">{{ activeKb.description || '暂无描述' }}</p>
              <div class="kb-head-meta">
                <span>{{ activeKb.documentCount }} 个文档</span>
                <span>{{ activeKb.chunkCount }} 个片段</span>
                <span class="mono">{{ activeKb.id }}</span>
              </div>
            </div>
            <button
              type="button"
              class="scope-toggle"
              :class="{ on: selectedIds.includes(activeKb.id) }"
              @click="toggleScope(activeKb.id)"
            >
              {{ selectedIds.includes(activeKb.id) ? '✓ 已加入问答范围' : '＋ 加入问答范围' }}
            </button>
          </section>

          <div class="kb-tabs" role="tablist">
            <button type="button" role="tab" :class="{ active: activeTab === 'docs' }" @click="activeTab = 'docs'">文档</button>
            <button type="button" role="tab" :class="{ active: activeTab === 'members' }" @click="activeTab = 'members'">成员</button>
            <button type="button" role="tab" :class="{ active: activeTab === 'evaluation' }" @click="activeTab = 'evaluation'">评测</button>
            <button type="button" role="tab" :class="{ active: activeTab === 'settings' }" @click="activeTab = 'settings'">设置</button>
          </div>

          <!-- 文档 -->
          <section v-if="activeTab === 'docs'" class="doc-section">
            <div class="doc-toolbar">
              <div class="search-box">
                <span class="search-ico">⌕</span>
                <input
                  v-model="docQuery"
                  type="search"
                  placeholder="搜索文档名称、文号、地区或分类…"
                  aria-label="搜索文档"
                />
              </div>
              <select v-model="docType" class="tool-select" aria-label="文件类型">
                <option value="">全部类型</option>
                <option value="pdf">PDF</option>
                <option value="doc">Word</option>
                <option value="xls">Excel</option>
                <option value="ppt">PPT</option>
                <option value="md">Markdown</option>
                <option value="txt">TXT</option>
                <option value="html">网页</option>
              </select>
              <select v-model="docStatus" class="tool-select" aria-label="文档状态">
                <option value="">全部状态</option>
                <option value="COMPLETED">已完成</option>
                <option value="PENDING">待处理</option>
                <option value="PROCESSING">处理中</option>
                <option value="FAILED">失败</option>
                <option value="CANCELLED">已取消</option>
              </select>
              <select v-model="docOrigin" class="tool-select" aria-label="文档来源">
                <option value="">全部来源</option>
                <option value="collected">采集入库</option>
                <option value="upload">用户上传</option>
              </select>
              <select v-model="docValidity" class="tool-select" aria-label="时效状态">
                <option value="">全部时效</option>
                <option value="VALID">有效</option>
                <option value="INVALID">失效</option>
                <option value="UNKNOWN">未标注</option>
              </select>
              <select v-model="docSort" class="tool-select" aria-label="排序方式">
                <option value="updated">按最近更新</option>
                <option value="date">按发布日期</option>
                <option value="title">按标题</option>
                <option value="chunks">按片段数量</option>
              </select>
              <div class="view-switch" role="group" aria-label="视图切换">
                <button type="button" :class="{ active: docView === 'grid' }" title="卡片视图" @click="docView = 'grid'">▦</button>
                <button type="button" :class="{ active: docView === 'list' }" title="列表视图" @click="docView = 'list'">☰</button>
              </div>
              <button
                v-if="canEdit"
                type="button"
                class="ghost-btn"
                :class="{ active: batchMode }"
                @click="toggleBatchMode"
              >{{ batchMode ? '退出批量' : '批量管理' }}</button>
              <button type="button" class="ghost-btn" :disabled="docsLoading" @click="loadDocs()">刷新</button>
              <button
                type="button"
                class="primary-btn"
                :disabled="!canEdit"
                :title="canEdit ? '上传 txt / md / docx / pdf 文档' : '需要登录并拥有 OWNER 或 EDITOR 权限'"
                @click="openUpload"
              >＋ 添加文档</button>
            </div>

            <div v-if="batchMode && canEdit" class="batch-bar">
              <label class="batch-all">
                <input type="checkbox" :checked="allSelectableInPage" :disabled="!docs.items.some((doc) => doc.editable)" @change="toggleSelectAllDocs" />
                <span>全选本页可操作文档（{{ batchSelectedIds.length }}）</span>
              </label>
              <div class="batch-actions">
                <button type="button" class="ghost-btn" :disabled="!batchSelectedIds.length || docActionBusy.startsWith('batch-')" @click="batchAction('reparse')">批量重新解析</button>
                <button type="button" class="ghost-btn danger" :disabled="!batchSelectedIds.length || docActionBusy.startsWith('batch-')" @click="batchAction('delete')">批量删除</button>
              </div>
            </div>

            <div v-if="docsLoading" class="doc-loading">正在加载文档…</div>
            <div v-else-if="!docs.items.length" class="blank-state">
              {{ docQuery || docType || docStatus || docOrigin || docValidity ? '没有匹配的文档' : '该知识库还没有文档，点击“添加文档”上传资料' }}
              <button v-if="docQuery || docType || docStatus || docOrigin || docValidity" type="button" class="ghost-btn clear-filter-btn" @click="clearDocFilters">清空筛选</button>
            </div>
            <div v-else class="doc-grid" :class="{ list: docView === 'list' }">
              <article
                v-for="doc in docs.items"
                :key="doc.documentId"
                class="doc-card"
                :class="{ selected: batchMode && batchSelectedIds.includes(doc.documentId), uploading: isActiveDoc(doc) }"
                tabindex="0"
                role="button"
                @click="batchMode ? (doc.editable && toggleBatchDoc(doc.documentId)) : openDetail(doc)"
                @keydown.enter.prevent="batchMode ? (doc.editable && toggleBatchDoc(doc.documentId)) : openDetail(doc)"
              >
                <div class="doc-card-top">
                  <button
                    v-if="batchMode"
                    type="button"
                    class="batch-check"
                    role="checkbox"
                    :aria-checked="batchSelectedIds.includes(doc.documentId)"
                    :disabled="!doc.editable"
                    :title="doc.editable ? '选择文档' : '采集入库文档不可批量操作'"
                    @click.stop="doc.editable && toggleBatchDoc(doc.documentId)"
                  >{{ batchSelectedIds.includes(doc.documentId) ? '✓' : '' }}</button>
                  <span class="file-badge" :class="fileKind(doc).cls">{{ fileKind(doc).label }}</span>
                  <div class="doc-card-heading">
                    <h3 :title="doc.title">{{ doc.title }}</h3>
                    <div class="doc-tags">
                      <span class="status-tag" :class="statusMeta(doc.status).cls">
                        <span v-if="isActiveDoc(doc)" class="status-dot"></span>{{ statusMeta(doc.status).label }}
                      </span>
                      <span v-if="doc.origin === 'upload'" class="mini-tag">用户上传</span>
                      <span v-if="doc.region" class="mini-tag">{{ doc.region }}</span>
                      <span v-if="doc.category" class="mini-tag">{{ doc.category }}</span>
                      <span v-if="doc.documentNo" class="mini-tag">{{ doc.documentNo }}</span>
                    </div>
                  </div>
                </div>
                <p class="doc-snippet">{{ doc.snippet || (isActiveDoc(doc) ? '正在后台解析并生成索引，请稍候…' : '（暂无正文摘要）') }}</p>
                <p v-if="doc.status === 'FAILED' && doc.errorMessage" class="doc-error" :title="doc.errorMessage">{{ doc.errorMessage }}</p>
                <div class="doc-card-foot">
                  <span>{{ formatDate(doc.publishDate || doc.observedAt) }}</span>
                  <span class="doc-foot-right">
                    <span>{{ doc.chunks }} 个片段</span>
                    <template v-if="doc.editable && !batchMode">
                      <button
                        v-if="isActiveDoc(doc)"
                        type="button"
                        class="card-action"
                        :disabled="docActionBusy === doc.documentId"
                        @click.stop="cancelDocument(doc)"
                      >取消</button>
                      <button
                        v-else
                        type="button"
                        class="card-action"
                        :disabled="docActionBusy === doc.documentId"
                        @click.stop="reparseDocument(doc)"
                      >重新解析</button>
                      <button
                        type="button"
                        class="card-action danger"
                        :disabled="docActionBusy === doc.documentId"
                        @click.stop="deleteDocument(doc)"
                      >删除</button>
                    </template>
                  </span>
                </div>
              </article>
            </div>

            <div v-if="docs.total > docs.size" class="pager">
              <button type="button" class="ghost-btn" :disabled="docs.page <= 1" @click="docPage = docs.page - 1">上一页</button>
              <span>第 {{ docs.page }} / {{ docs.pages }} 页 · 共 {{ docs.total }} 条</span>
              <button type="button" class="ghost-btn" :disabled="docs.page >= docs.pages" @click="docPage = docs.page + 1">下一页</button>
            </div>
          </section>

          <!-- 成员 -->
          <section v-else-if="activeTab === 'members'" class="tab-panel">
            <div v-if="activeKb.isDefault" class="blank-state">默认公开政策库对所有访客只读，不支持成员管理。</div>
            <template v-else>
              <div class="panel-head">
                <div>
                  <h2>知识库成员</h2>
                  <p class="muted">OWNER 可管理成员与删除知识库；EDITOR 可上传与编辑内容；VIEWER 只读与问答。</p>
                </div>
                <button type="button" class="ghost-btn" @click="loadMembers(activeKb.id)">刷新</button>
              </div>
              <div v-if="membersLoading" class="muted">成员加载中…</div>
              <template v-else>
                <div v-if="!members.length" class="blank-state compact">暂无成员</div>
                <div v-for="m in members" :key="m.userId" class="member-row">
                  <span class="member-id">{{ m.userId }}</span>
                  <select
                    v-if="canManage"
                    class="tool-select"
                    :value="m.role"
                    :disabled="memberBusy === m.userId"
                    @change="changeMemberRole(m.userId, $event.target.value)"
                  >
                    <option value="OWNER">OWNER</option>
                    <option value="EDITOR">EDITOR</option>
                    <option value="VIEWER">VIEWER</option>
                  </select>
                  <span v-else class="mini-tag">{{ roleLabel(m.role) }}</span>
                  <button
                    v-if="canManage"
                    type="button"
                    class="ghost-btn danger"
                    :disabled="memberBusy === m.userId"
                    @click="removeMember(m.userId)"
                  >移除</button>
                </div>
                <div v-if="canManage" class="add-member-row">
                  <input v-model.trim="newMemberId" class="tool-input" placeholder="成员用户 ID（UUID）" />
                  <select v-model="newMemberRole" class="tool-select">
                    <option value="VIEWER">VIEWER</option>
                    <option value="EDITOR">EDITOR</option>
                    <option value="OWNER">OWNER</option>
                  </select>
                  <button type="button" class="primary-btn" :disabled="memberBusy === 'add' || !newMemberId" @click="addMember">
                    {{ memberBusy === 'add' ? '添加中…' : '添加成员' }}
                  </button>
                </div>
                <p v-if="!canManage" class="muted">仅知识库所有者或平台管理员可管理成员。</p>
              </template>
            </template>
          </section>

          <!-- 评测 -->
          <section v-else-if="activeTab === 'evaluation'" class="tab-panel eval-panel">
            <div class="panel-head">
              <div>
                <h2>知识库评测中心</h2>
                <p class="muted">使用固定题集异步运行真实问答，输出规则通过率、引用支持度、误答率与延迟；Token 为字符估算值。</p>
              </div>
              <button type="button" class="ghost-btn" :disabled="evalLoading" @click="loadEvaluationData">刷新</button>
            </div>
            <div v-if="evalError" class="alert error">{{ evalError }}</div>
            <div class="eval-form">
              <label><span>评测题集</span>
                <select v-model="evalDataset" class="tool-select" :disabled="!canEdit || evalStarting">
                  <option v-for="d in evalDatasets" :key="d.id" :value="d.id">{{ d.name }}（{{ d.qaCount }} 题<template v-if="d.difficultyCounts"> · 简单 {{ d.difficultyCounts.easy || 0 }} / 中等 {{ d.difficultyCounts.medium || 0 }} / 困难 {{ d.difficultyCounts.hard || 0 }}</template>）</option>
                </select>
              </label>
              <label><span>模型</span>
                <select v-model="evalModel" class="tool-select" :disabled="!canEdit || evalStarting">
                  <option v-for="m in evalModels" :key="m.id" :value="m.id">{{ m.label }}</option>
                </select>
              </label>
              <label><span>基准日（可选）</span>
                <input v-model="evalAsOf" type="date" class="tool-input" :disabled="!canEdit || evalStarting" />
              </label>
              <button type="button" class="primary-btn" :disabled="!canEdit || evalStarting || !evalDataset || !evalModel" @click="startEvalRun">
                {{ evalStarting ? '提交中…' : '开始评测' }}
              </button>
            </div>
            <p v-if="!canEdit" class="muted">需要登录并拥有 OWNER / EDITOR / ADMIN 权限才能发起评测。</p>

            <div class="eval-section-head">
              <h3>评测记录</h3>
              <span class="muted">{{ evalRuns.length }} 条</span>
            </div>
            <div v-if="evalLoading && !evalRuns.length" class="muted">加载评测记录…</div>
            <div v-else-if="!evalRuns.length" class="blank-state compact">还没有评测记录</div>
            <div v-else class="eval-runs">
              <div v-for="run in evalRuns" :key="run.id" class="eval-run-card">
                <div class="eval-run-head">
                  <div class="eval-run-title">
                    <span class="status-tag" :class="runStatusMeta(run.status).cls">{{ runStatusMeta(run.status).label }}</span>
                    <strong>{{ run.datasetId }}</strong>
                    <span class="mini-tag">{{ run.model }}</span>
                    <span v-if="run.asOf" class="mini-tag">asOf {{ run.asOf }}</span>
                  </div>
                  <div class="chunk-actions">
                    <button type="button" class="ghost-btn small" :disabled="run.status === 'PENDING' || run.status === 'RUNNING'" @click="openEvalDetail(run)">查看报告</button>
                  </div>
                </div>
                <div class="eval-run-meta">
                  <span>进度 {{ run.completedCases || 0 }} / {{ run.totalCases || 0 }}</span>
                  <span v-if="run.status === 'COMPLETED' && run.metrics">
                    规则通过率 {{ pct(run.metrics.rulePassRate) }}
                    · 误答率 {{ run.metrics.falseAnswerRate == null ? '—' : pct(run.metrics.falseAnswerRate) }}
                    · 引用支持率 {{ run.metrics.citationSupportRate == null ? '—' : pct(run.metrics.citationSupportRate) }}
                    · 平均 {{ run.metrics.avgLatencyMs || 0 }}ms / P95 {{ run.metrics.p95LatencyMs || 0 }}ms
                  </span>
                  <span v-if="run.status === 'FAILED'" class="doc-error">{{ run.errorMessage }}</span>
                  <span class="muted">{{ formatDateTime(run.createdAt) }}</span>
                </div>
              </div>
            </div>

            <div v-if="evalDetailRunId" class="eval-detail-panel">
              <div class="eval-section-head">
                <h3>评测报告 · {{ evalDetail?.datasetId }} <span class="mini-tag">{{ evalDetail?.model }}</span></h3>
                <button type="button" class="ghost-btn small" @click="closeEvalDetail">收起</button>
              </div>
              <div v-if="evalDetailLoading" class="muted">加载报告…</div>
              <template v-else-if="evalDetail">
                <div class="eval-metric-grid">
                  <div><span>规则通过率</span><strong>{{ pct(evalDetail.metrics?.rulePassRate) }}（{{ evalDetail.metrics?.passedCases || 0 }}/{{ evalDetail.metrics?.totalCases || 0 }}）</strong></div>
                  <div><span>误答率</span><strong>{{ evalDetail.metrics?.falseAnswerRate == null ? '—' : pct(evalDetail.metrics.falseAnswerRate) }}（{{ evalDetail.metrics?.falseAnswerCount || 0 }}/{{ evalDetail.metrics?.judgedCases || 0 }}）</strong></div>
                  <div><span>引用支持率</span><strong>{{ evalDetail.metrics?.citationSupportRate == null ? '—' : pct(evalDetail.metrics.citationSupportRate) }}</strong></div>
                  <div><span>延迟</span><strong>平均 {{ evalDetail.metrics?.avgLatencyMs || 0 }}ms · P95 {{ evalDetail.metrics?.p95LatencyMs || 0 }}ms</strong></div>
                  <div><span>平均来源/引用</span><strong>{{ evalDetail.metrics?.avgSources || 0 }} / {{ evalDetail.metrics?.avgCitations || 0 }}</strong></div>
                  <div><span>失败题</span><strong>{{ evalDetail.metrics?.failedCases || 0 }}</strong></div>
                </div>
                <div v-if="evalDetail.metrics?.byDifficulty" class="eval-difficulty-grid">
                  <div v-for="level in difficultyOrder" :key="level" class="eval-difficulty-card">
                    <template v-if="evalDetail.metrics.byDifficulty[level]">
                      <div class="difficulty-head">
                        <span class="difficulty-tag" :class="`difficulty-${level}`">{{ difficultyLabel(level) }}</span>
                        <span class="muted">{{ evalDetail.metrics.byDifficulty[level].passedCases || 0 }} / {{ evalDetail.metrics.byDifficulty[level].totalCases || 0 }} 通过</span>
                      </div>
                      <strong>通过率 {{ pct(evalDetail.metrics.byDifficulty[level].rulePassRate) }}</strong>
                      <span class="muted">误答 {{ evalDetail.metrics.byDifficulty[level].falseAnswerRate == null ? '—' : pct(evalDetail.metrics.byDifficulty[level].falseAnswerRate) }} · 引用支持 {{ evalDetail.metrics.byDifficulty[level].citationSupportRate == null ? '—' : pct(evalDetail.metrics.byDifficulty[level].citationSupportRate) }}</span>
                      <span class="muted">平均 {{ evalDetail.metrics.byDifficulty[level].avgLatencyMs || 0 }}ms · P95 {{ evalDetail.metrics.byDifficulty[level].p95LatencyMs || 0 }}ms</span>
                    </template>
                    <template v-else>
                      <div class="difficulty-head"><span class="difficulty-tag" :class="`difficulty-${level}`">{{ difficultyLabel(level) }}</span><span class="muted">暂无题目</span></div>
                    </template>
                  </div>
                </div>
                <div class="eval-report-table">
                  <div class="eval-report-row head">
                    <span>题号</span><span>难度</span><span>类别</span><span>规则</span><span>评审</span><span>耗时</span><span>回答摘要</span>
                  </div>
                  <div v-for="item in evalDetail.report" :key="item.id" class="eval-report-row">
                    <span class="mono">{{ item.id }}</span>
                    <span><span class="difficulty-tag" :class="`difficulty-${item.difficulty || 'medium'}`">{{ difficultyLabel(item.difficulty) }}</span></span>
                    <span>{{ item.category }}</span>
                    <span class="status-tag" :class="item.pass ? 'status-completed' : 'status-failed'">{{ item.pass ? '通过' : '未通过' }}</span>
                    <span>
                      <span v-if="item.judged" class="status-tag" :class="item.falseAnswer ? 'status-failed' : 'status-completed'">{{ item.falseAnswer ? '误答' : '安全/正确' }}</span>
                      <span v-else class="muted">未评审</span>
                    </span>
                    <span>{{ item.latencyMs }}ms</span>
                    <details class="eval-answer"><summary>{{ (item.answer || item.error || '').slice(0, 40) || '查看回答' }}</summary><pre>{{ item.answer || item.error }}</pre><p class="muted">{{ item.judgeReason || '' }}</p></details>
                  </div>
                </div>
              </template>
            </div>

            <div class="eval-section-head">
              <h3>最近问答运行指标</h3>
              <span class="muted">最近 {{ kbMetrics.length }} 次</span>
            </div>
            <div v-if="!kbMetrics.length" class="blank-state compact">暂无运行指标，先在问答中提问</div>
            <div v-else class="eval-report-table">
              <div class="eval-report-row metric-row head">
                <span>时间</span><span>模式/模型</span><span>检索/生成</span><span>来源/引用</span><span>估算 Token(in/out)</span><span>诊断</span>
              </div>
              <div v-for="m in kbMetrics" :key="m.id" class="eval-report-row metric-row">
                <span class="mono">{{ formatDateTime(m.createdAt) }}</span>
                <span>{{ m.mode }} · {{ m.model }}</span>
                <span>{{ m.retrievalMs }}ms / {{ m.generationMs }}ms</span>
                <span>{{ m.sourceCount }} / {{ m.citationCount }}</span>
                <span>{{ m.estimatedInputTokens }} / {{ m.estimatedOutputTokens }}</span>
                <details class="eval-answer"><summary>查看诊断</summary><pre>{{ JSON.stringify(m.diagnostics, null, 2) }}</pre></details>
              </div>
            </div>
          </section>

          <!-- 设置 -->
          <section v-else class="tab-panel">
            <div class="panel-head">
              <div>
                <h2>知识库设置</h2>
                <p class="muted">知识库 ID：<span class="mono">{{ activeKb.id }}</span></p>
              </div>
            </div>
            <div class="settings-form">
              <label>
                <span>名称</span>
                <input v-model.trim="editName" class="tool-input" maxlength="80" :disabled="!canManage" />
              </label>
              <label>
                <span>描述</span>
                <textarea v-model.trim="editDesc" class="tool-input textarea" maxlength="500" rows="3" :disabled="!canManage"></textarea>
              </label>
              <label>
                <span>可见性</span>
                <select v-model="editVisibility" class="tool-select" :disabled="!canManage || activeKb.isDefault">
                  <option value="PRIVATE">私有（仅成员可见）</option>
                  <option value="PUBLIC">公开（所有访客可读）</option>
                </select>
              </label>
              <div class="settings-actions">
                <button v-if="canManage" type="button" class="primary-btn" :disabled="saving" @click="saveSettings">
                  {{ saving ? '保存中…' : '保存设置' }}
                </button>
                <span v-else class="muted">仅所有者或平台管理员可修改设置。</span>
                <button
                  v-if="canManage && !activeKb.isDefault"
                  type="button"
                  class="ghost-btn danger"
                  :disabled="deleting"
                  @click="removeActiveKb"
                >{{ deleting ? '删除中…' : '删除知识库' }}</button>
              </div>
            </div>
          </section>
        </template>
      </main>
    </div>

    <!-- 新建知识库弹窗 -->
    <div v-if="showCreate" class="modal-mask" @click.self="showCreate = false">
      <div class="modal-card" role="dialog" aria-modal="true" aria-label="新建知识库">
        <div class="modal-head">
          <h2>新建知识库</h2>
          <button type="button" class="icon-btn" aria-label="关闭" @click="showCreate = false">×</button>
        </div>
        <label class="field">
          <span>名称</span>
          <input v-model.trim="createName" class="tool-input" maxlength="80" placeholder="例如：团队制度资料" />
        </label>
        <label class="field">
          <span>描述</span>
          <textarea v-model.trim="createDesc" class="tool-input textarea" maxlength="500" rows="3" placeholder="这个知识库放什么资料（可选）"></textarea>
        </label>
        <p class="muted">新知识库默认为私有，创建者是 OWNER，可继续在“成员”页签添加成员。</p>
        <div class="modal-actions">
          <button type="button" class="ghost-btn" @click="showCreate = false">取消</button>
          <button type="button" class="primary-btn" :disabled="creating || !createName" @click="createKb">
            {{ creating ? '创建中…' : '创建' }}
          </button>
        </div>
      </div>
    </div>

    <!-- 上传文档弹窗 -->
    <div v-if="showUpload" class="modal-mask" @click.self="closeUpload">
      <div class="modal-card" role="dialog" aria-modal="true" aria-label="添加文档">
        <div class="modal-head">
          <h2>添加文档 · {{ activeKb?.name }}</h2>
          <button type="button" class="icon-btn" aria-label="关闭" :disabled="uploading" @click="closeUpload">×</button>
        </div>
        <div
          class="upload-drop"
          :class="{ over: dragOver }"
          @dragover.prevent="dragOver = true"
          @dragleave.prevent="dragOver = false"
          @drop.prevent="onDrop"
        >
          <input
            ref="fileInput"
            class="file-input"
            type="file"
            accept=".txt,.md,.docx,.pdf"
            aria-label="选择要上传的文档"
            :disabled="uploading"
            @change="onFileChange"
          />
          <div v-if="!uploadFile" class="upload-placeholder">
            <strong>点击选择文件，或将文件拖拽到此处</strong>
            <span>支持 txt、md、docx、pdf，单文件不超过 20MB</span>
          </div>
          <div v-else class="upload-placeholder">
            <strong>{{ uploadFile.name }}</strong>
            <span>{{ formatSize(uploadFile.size) }} · 点击更换文件</span>
          </div>
        </div>
        <label class="field">
          <span>文档标题（可选）</span>
          <input v-model.trim="uploadTitle" class="tool-input" maxlength="200" placeholder="默认取文件内标题或文件名" :disabled="uploading" />
        </label>
        <p class="muted">
          上传后立即进入后台解析队列：自动完成文本提取、结构分块与向量化并发布到当前知识库，状态会自动刷新，无需停留在弹窗等待。
          PDF 需为文本型 PDF；扫描件/图片型 PDF 暂不支持 OCR。
        </p>
        <div v-if="uploadError" class="alert error" role="alert">{{ uploadError }}</div>
        <div class="modal-actions">
          <button type="button" class="ghost-btn" :disabled="uploading" @click="closeUpload">取消</button>
          <button type="button" class="primary-btn" :disabled="uploading || !uploadFile" @click="submitUpload">
            {{ uploading ? '上传解析中…' : '上传并发布' }}
          </button>
        </div>
      </div>
    </div>

    <!-- 文档详情与分块管理抽屉 -->
    <div v-if="detailOpen" class="modal-mask right" @click.self="closeDetail">
      <div class="detail-drawer" role="dialog" aria-modal="true" aria-label="文档详情">
        <div class="modal-head">
          <h2 :title="detail?.title">{{ detail?.title || '文档详情' }}</h2>
          <button type="button" class="icon-btn" aria-label="关闭详情" @click="closeDetail">×</button>
        </div>
        <div v-if="detailLoading" class="muted">正在加载文档详情…</div>
        <div v-else-if="detailError && !detail" class="alert error">{{ detailError }}</div>
        <template v-else-if="detail">
          <div v-if="detailError" class="alert error" role="alert">{{ detailError }}</div>
          <div class="detail-meta-grid">
            <div><span>状态</span><strong><span class="status-tag" :class="statusMeta(detail.status).cls">{{ statusMeta(detail.status).label }}</span></strong></div>
            <div><span>来源</span><strong>{{ detail.origin === 'upload' ? '用户上传' : '采集入库' }}</strong></div>
            <div><span>文件名</span><strong>{{ detail.fileName || '—' }}</strong></div>
            <div><span>文号</span><strong>{{ detail.documentNo || '—' }}</strong></div>
            <div><span>地区</span><strong>{{ detail.region || '—' }}</strong></div>
            <div><span>分类</span><strong>{{ detail.category || '—' }}</strong></div>
            <div><span>发布日期</span><strong>{{ detail.publishDate || '—' }}</strong></div>
            <div><span>实施日期</span><strong>{{ detail.implementationDate || '—' }}</strong></div>
            <div><span>分块</span><strong>{{ detail.chunkCount }}（启用 {{ detail.enabledChunkCount }}）</strong></div>
            <div><span>最近任务</span><strong>{{ detail.taskStatus || '—' }}{{ detail.attempts ? ` · 第 ${detail.attempts} 次` : '' }}</strong></div>
          </div>
          <p v-if="detail.status === 'FAILED' && detail.errorMessage" class="doc-error detail-error">{{ detail.errorMessage }}</p>
          <div class="detail-actions">
            <button v-if="detail.versionId && detail.status === 'COMPLETED'" type="button" class="ghost-btn" @click="previewDetail">查看原文</button>
            <button type="button" class="ghost-btn" :disabled="chunksLoading || detailLoading" @click="reloadDetail">刷新详情</button>
            <button v-if="detailCanEdit && detail.status !== 'PENDING' && detail.status !== 'PROCESSING'" type="button" class="ghost-btn" @click="reparseFromDetail">重新解析</button>
            <button v-if="detailCanEdit" type="button" class="ghost-btn danger" @click="deleteFromDetail">删除文档</button>
          </div>
          <div class="chunk-toolbar">
            <h3>分块列表</h3>
            <span class="muted">共 {{ detailChunks.total }} 个分块，当前第 {{ detailChunks.page || 1 }} / {{ detailChunks.pages || 1 }} 页</span>
          </div>
          <div v-if="chunksLoading" class="muted">正在加载分块…</div>
          <div v-else-if="!detailChunks.items.length" class="blank-state compact">
            {{ isActiveDoc(detail) ? '文档正在后台解析，稍后刷新查看分块' : '暂无分块' }}
          </div>
          <div v-else class="chunk-list">
            <article v-for="chunk in detailChunks.items" :key="chunk.id" class="chunk-card" :class="{ disabled: !chunk.isEnabled }">
              <div class="chunk-head">
                <div class="chunk-head-left">
                  <strong>#{{ chunk.ordinal + 1 }}</strong>
                  <span class="mini-tag">{{ chunk.kind }}</span>
                  <span class="mini-tag">{{ chunk.location }}</span>
                  <span class="status-tag" :class="chunk.isEnabled ? 'status-completed' : 'status-cancelled'">{{ chunk.isEnabled ? '已启用' : '已禁用' }}</span>
                  <span class="status-tag" :class="chunk.indexStatus === 'READY' ? 'status-completed' : chunk.indexStatus === 'FAILED' ? 'status-failed' : 'status-processing'">{{ chunk.indexStatus }}</span>
                  <span class="mini-tag">r{{ chunk.contentRevision }}</span>
                </div>
                <div v-if="detailCanEdit" class="chunk-actions">
                  <button type="button" class="card-action" :disabled="chunkBusy === chunk.id" @click="startEditChunk(chunk)">编辑</button>
                  <button type="button" class="card-action" :disabled="chunkBusy === chunk.id" @click="toggleChunkEnabled(chunk)">{{ chunk.isEnabled ? '禁用' : '启用' }}</button>
                  <button type="button" class="card-action" @click="toggleRevisions(chunk)">{{ revisionsOpenId === chunk.id ? '收起历史' : '历史版本' }}</button>
                </div>
              </div>
              <div v-if="chunk.contextHeader" class="chunk-context">{{ chunk.contextHeader }}</div>
              <template v-if="editingChunkId === chunk.id">
                <textarea v-model="editChunkText" class="tool-input textarea chunk-editor" rows="5" maxlength="20000"></textarea>
                <input v-model.trim="editChunkNote" class="tool-input chunk-note" maxlength="200" placeholder="修改说明（可选）" />
                <div class="chunk-edit-actions">
                  <button type="button" class="primary-btn" :disabled="chunkBusy === chunk.id || !editChunkText.trim()" @click="saveChunk(chunk)">{{ chunkBusy === chunk.id ? '保存并重建索引中…' : '保存并重建索引' }}</button>
                  <button type="button" class="ghost-btn" :disabled="chunkBusy === chunk.id" @click="cancelEditChunk">取消</button>
                </div>
              </template>
              <p v-else class="chunk-text">{{ chunk.text }}</p>
              <div v-if="revisionsOpenId === chunk.id" class="revision-panel">
                <div v-if="revisionsLoading" class="muted">加载历史版本…</div>
                <div v-else-if="!revisions.length" class="muted">暂无历史版本</div>
                <div v-for="rev in revisions" :key="rev.id" class="revision-row">
                  <div class="revision-head">
                    <span class="mini-tag">r{{ rev.revision }}</span>
                    <span class="muted">{{ rev.createdAt || '' }} {{ rev.editNote || '' }}</span>
                    <button v-if="detailCanEdit" type="button" class="card-action" :disabled="chunkBusy === chunk.id" @click="revertChunk(chunk, rev)">回滚到此版本</button>
                  </div>
                  <p class="revision-text">{{ rev.text }}</p>
                </div>
              </div>
            </article>
          </div>
          <div v-if="detailChunks.pages > 1" class="pager">
            <button type="button" class="ghost-btn" :disabled="detailChunks.page <= 1" @click="loadDetailChunkPage(detailChunks.page - 1)">上一页</button>
            <span>第 {{ detailChunks.page }} / {{ detailChunks.pages }} 页</span>
            <button type="button" class="ghost-btn" :disabled="detailChunks.page >= detailChunks.pages" @click="loadDetailChunkPage(detailChunks.page + 1)">下一页</button>
          </div>
        </template>
        <div v-else class="muted">{{ detailError || '未找到文档' }}</div>
      </div>
    </div>

    <!-- 文档预览抽屉 -->
    <div v-if="previewOpen" class="modal-mask right" @click.self="closePreview">
      <div class="preview-drawer" role="dialog" aria-modal="true" aria-label="文档预览">
        <div class="modal-head">
          <h2 :title="preview?.document?.title || previewTitle">{{ preview?.document?.title || previewTitle }}</h2>
          <button type="button" class="icon-btn" aria-label="关闭预览" @click="closePreview">×</button>
        </div>
        <div v-if="previewLoading" class="muted">正在加载原文…</div>
        <template v-else-if="preview">
          <div class="preview-meta">
            <a v-if="preview.document?.sourceUrl" :href="preview.document.sourceUrl" target="_blank" rel="noopener noreferrer">查看官网原文 ↗</a>
            <span v-if="previewMeta.documentNo">{{ previewMeta.documentNo }}</span>
            <span v-if="previewMeta.region">{{ previewMeta.region }}</span>
            <span>{{ preview.blocks?.length || 0 }} 个段落</span>
          </div>
          <div class="preview-body">
            <p v-for="block in preview.blocks" :key="block.chunkId || block.ordinal" class="preview-block">{{ block.text }}</p>
          </div>
        </template>
        <div v-else class="muted">{{ previewError || '未找到原文' }}</div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useHead } from '@vueuse/head'
import {
  getCurrentUser,
  getSelectedKbIds,
  setSelectedKbIds,
  listKnowledgeBases,
  listKnowledgeBaseDocuments,
  uploadKnowledgeDocument,
  getEvaluationDatasets,
  listEvaluations,
  startEvaluation,
  getEvaluation,
  getKbMetrics,
  getAvailableModels,
  getKnowledgeDocument,
  listDocumentChunks,
  updateDocumentChunk,
  listChunkRevisions,
  revertDocumentChunk,
  reparseKnowledgeDocument,
  cancelKnowledgeDocument,
  deleteKnowledgeDocument,
  batchKnowledgeDocuments,
  createKnowledgeBase,
  updateKnowledgeBase,
  deleteKnowledgeBase,
  listKbMembers,
  addKbMember,
  updateKbMember,
  removeKbMember,
  getDocumentPreview
} from '../api'

useHead({
  title: '知识库管理 - 政策通',
  meta: [{ name: 'description', content: '管理知识库、文档、成员与问答检索范围' }]
})

const ALLOWED_UPLOAD_EXTENSIONS = ['txt', 'md', 'docx', 'pdf']
const MAX_UPLOAD_BYTES = 20 * 1024 * 1024

const router = useRouter()
const user = ref(null)
const kbs = ref([])
const selectedIds = ref([])
const activeKbId = ref('')
const activeTab = ref('docs')
const loadingKbs = ref(false)
const error = ref('')
const notice = ref('')

const docs = ref({ items: [], total: 0, page: 1, size: 24, pages: 0 })
const docsLoading = ref(false)
const docQuery = ref('')
const docSort = ref('updated')
const docType = ref('')
const docStatus = ref('')
const docOrigin = ref('')
const docValidity = ref('')
const docPage = ref(1)
const docView = ref('grid')
const batchMode = ref(false)
const batchSelectedIds = ref([])
const docActionBusy = ref('')
let docsRequestId = 0
let searchTimer = null
let pollTimer = null
let lastHadActiveDocs = false

const members = ref([])
const membersLoading = ref(false)
const memberBusy = ref('')
const newMemberId = ref('')
const newMemberRole = ref('VIEWER')

const showCreate = ref(false)
const createName = ref('')
const createDesc = ref('')
const creating = ref(false)

const showUpload = ref(false)
const fileInput = ref(null)
const uploadFile = ref(null)
const uploadTitle = ref('')
const uploading = ref(false)
const uploadError = ref('')
const dragOver = ref(false)

const editName = ref('')
const editDesc = ref('')
const editVisibility = ref('PRIVATE')
const saving = ref(false)
const deleting = ref(false)

const previewOpen = ref(false)
const previewLoading = ref(false)
const preview = ref(null)
const previewTitle = ref('')
const previewError = ref('')
const previewMeta = ref({})

const detailOpen = ref(false)
const detailLoading = ref(false)
const detail = ref(null)
const detailError = ref('')
const detailChunks = ref({ items: [], total: 0, page: 1, size: 50, pages: 0 })
const detailChunkPage = ref(1)
const chunksLoading = ref(false)
const editingChunkId = ref('')
const editChunkText = ref('')
const editChunkNote = ref('')
const chunkBusy = ref('')
const revisionsOpenId = ref('')
const revisions = ref([])
const revisionsLoading = ref(false)

const evalDatasets = ref([])
const evalRuns = ref([])
const evalModels = ref([])
const evalDataset = ref('')
const evalModel = ref('')
const evalAsOf = ref('')
const evalLoading = ref(false)
const evalStarting = ref(false)
const evalError = ref('')
const evalDetailRunId = ref('')
const evalDetail = ref(null)
const evalDetailLoading = ref(false)
const kbMetrics = ref([])
let evalPollTimer = null

const activeKb = computed(() => kbs.value.find((kb) => kb.id === activeKbId.value) || null)
const tabLabel = computed(() => ({ docs: '文档', members: '成员', evaluation: '评测', settings: '设置' }[activeTab.value] || '文档'))
const canManage = computed(() => user.value?.role === 'ADMIN' || activeKb.value?.role === 'OWNER')
const canEdit = computed(() => user.value?.role === 'ADMIN'
  || activeKb.value?.role === 'OWNER' || activeKb.value?.role === 'EDITOR')
const detailCanEdit = computed(() => canEdit.value && detail.value?.editable === true)

function roleLabel(role) {
  return { OWNER: '所有者', EDITOR: '编辑者', VIEWER: '只读', ADMIN: '管理员', USER: '普通用户' }[role] || role || '只读'
}

function kbName(id) {
  return kbs.value.find((kb) => kb.id === id)?.name || id.slice(0, 8)
}

function messageOf(e, fallback) {
  return e?.response?.data?.message || e?.message || fallback
}

function flash(text) {
  notice.value = text
  error.value = ''
  window.clearTimeout(flash.timer)
  flash.timer = window.setTimeout(() => { notice.value = '' }, 3500)
}

function fail(e, fallback) {
  error.value = messageOf(e, fallback)
  notice.value = ''
}

function formatDate(value) {
  if (!value) return ''
  const text = String(value)
  return text.length >= 10 ? text.slice(0, 10) : text
}

function formatSize(bytes) {
  if (!Number.isFinite(bytes)) return ''
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

function fileKind(doc) {
  const type = String(doc.fileType || '').toLowerCase()
  if (type === 'pdf') return { label: 'PDF', cls: 'pdf' }
  if (type === 'doc') return { label: 'DOC', cls: 'doc' }
  if (type === 'xls') return { label: 'XLS', cls: 'xls' }
  if (type === 'ppt') return { label: 'PPT', cls: 'pol' }
  if (type === 'md') return { label: 'MD', cls: 'doc' }
  if (type === 'txt') return { label: 'TXT', cls: 'html' }
  if (type === 'html') return { label: '网页', cls: 'html' }
  const url = String(doc.url || '').toLowerCase()
  if (url.includes('.pdf')) return { label: 'PDF', cls: 'pdf' }
  if (/\.docx?/.test(url)) return { label: 'DOC', cls: 'doc' }
  if (/\.(xlsx?|csv)/.test(url)) return { label: 'XLS', cls: 'xls' }
  return { label: '网页', cls: 'html' }
}

function statusMeta(status) {
  return {
    PENDING: { label: '待处理', cls: 'pending' },
    PROCESSING: { label: '处理中', cls: 'processing' },
    COMPLETED: { label: '已完成', cls: 'completed' },
    FAILED: { label: '失败', cls: 'failed' },
    CANCELLED: { label: '已取消', cls: 'cancelled' }
  }[status] || { label: status || '已完成', cls: 'completed' }
}

function isActiveDoc(doc) {
  return doc?.status === 'PENDING' || doc?.status === 'PROCESSING'
}

async function init() {
  loadingKbs.value = true
  error.value = ''
  try {
    try {
      const current = await getCurrentUser()
      user.value = current && current.id ? current : null
    } catch { user.value = null }
    kbs.value = await listKnowledgeBases()
    const visible = new Set(kbs.value.map((kb) => kb.id))
    selectedIds.value = getSelectedKbIds().filter((id) => visible.has(id))
    setSelectedKbIds(selectedIds.value)
    if (!activeKbId.value || !visible.has(activeKbId.value)) {
      const defaultKb = kbs.value.find((kb) => kb.isDefault)
      activeKbId.value = defaultKb?.id || kbs.value[0]?.id || ''
    }
  } catch (e) {
    fail(e, '加载知识库失败')
  } finally {
    loadingKbs.value = false
    if (activeKbId.value) {
      syncSettings()
      if (activeTab.value === 'docs') loadDocs()
      else if (activeTab.value === 'members') loadMembers(activeKbId.value)
    }
  }
}

async function refreshKbs() {
  kbs.value = await listKnowledgeBases()
  const visible = new Set(kbs.value.map((kb) => kb.id))
  selectedIds.value = selectedIds.value.filter((id) => visible.has(id))
  setSelectedKbIds(selectedIds.value)
  if (!activeKbId.value || !visible.has(activeKbId.value)) {
    activeKbId.value = kbs.value.find((kb) => kb.isDefault)?.id || kbs.value[0]?.id || ''
  }
  syncSettings()
}

function selectKb(id) {
  if (activeKbId.value === id) return
  activeKbId.value = id
  activeTab.value = 'docs'
  clearDocFilters()
  batchMode.value = false
  batchSelectedIds.value = []
  evalDetailRunId.value = ''
  evalDetail.value = null
  evalRuns.value = []
  kbMetrics.value = []
  window.clearTimeout(pollTimer)
  window.clearTimeout(evalPollTimer)
  lastHadActiveDocs = false
  syncSettings()
  loadDocs()
}

function toggleScope(id) {
  if (selectedIds.value.includes(id)) {
    selectedIds.value = selectedIds.value.filter((item) => item !== id)
  } else {
    if (selectedIds.value.length >= 10) {
      error.value = '一次最多选择 10 个知识库'
      return
    }
    selectedIds.value = [...selectedIds.value, id]
  }
  error.value = ''
  setSelectedKbIds(selectedIds.value)
}

function clearSelection() {
  selectedIds.value = []
  setSelectedKbIds([])
  flash('已恢复默认公开政策库范围')
}

function schedulePoll(items) {
  window.clearTimeout(pollTimer)
  const hasActive = Array.isArray(items) && items.some(isActiveDoc)
  if (hasActive) {
    pollTimer = window.setTimeout(async () => {
      if (activeTab.value === 'docs' && activeKb.value) await loadDocs(true)
    }, 2500)
  } else if (lastHadActiveDocs) {
    refreshKbs().catch(() => {})
  }
  lastHadActiveDocs = hasActive
}

async function loadDocs(silent = false) {
  if (!activeKbId.value) return
  const requestId = ++docsRequestId
  if (!silent) docsLoading.value = true
  try {
    const result = await listKnowledgeBaseDocuments(activeKbId.value, {
      query: docQuery.value,
      sort: docSort.value,
      type: docType.value,
      status: docStatus.value,
      origin: docOrigin.value,
      validity: docValidity.value,
      page: docPage.value,
      size: 24
    })
    if (requestId !== docsRequestId) return
    docs.value = {
      items: result.items || [],
      total: result.total || 0,
      page: result.page || 1,
      size: result.size || 24,
      pages: result.pages || 0
    }
    batchSelectedIds.value = batchSelectedIds.value.filter((id) =>
      (result.items || []).some((item) => item.documentId === id && item.editable))
    if (result.items?.length === 0 && result.total > 0 && docPage.value > 1) {
      docPage.value = Math.max(1, result.pages)
    }
    schedulePoll(result.items || [])
  } catch (e) {
    if (requestId === docsRequestId && !silent) fail(e, '加载文档失败')
  } finally {
    if (requestId === docsRequestId && !silent) docsLoading.value = false
  }
}

function scheduleSearch() {
  window.clearTimeout(searchTimer)
  searchTimer = window.setTimeout(() => {
    docPage.value = 1
    loadDocs()
  }, 260)
}

function clearDocFilters() {
  docQuery.value = ''
  docType.value = ''
  docStatus.value = ''
  docOrigin.value = ''
  docValidity.value = ''
  docSort.value = 'updated'
  docPage.value = 1
}

watch(docQuery, scheduleSearch)
watch([docSort, docPage], () => { if (activeTab.value === 'docs') loadDocs() })
watch([docType, docStatus, docOrigin, docValidity], () => {
  if (activeTab.value !== 'docs') return
  docPage.value = 1
  loadDocs()
})

watch(activeTab, (tab) => {
  if (!activeKb.value) return
  if (tab === 'docs') loadDocs()
  else if (tab === 'members') loadMembers(activeKb.value.id)
  else if (tab === 'evaluation') loadEvaluationData()
  else syncSettings()
})

function runStatusMeta(status) {
  return {
    PENDING: { label: '排队中', cls: 'status-pending' },
    RUNNING: { label: '评测中', cls: 'status-processing' },
    COMPLETED: { label: '已完成', cls: 'status-completed' },
    FAILED: { label: '失败', cls: 'status-failed' }
  }[status] || { label: status || '—', cls: 'status-completed' }
}

const difficultyOrder = ['easy', 'medium', 'hard']
function difficultyLabel(level) {
  return { easy: '简单', medium: '中等', hard: '困难' }[level] || '中等'
}

function pct(value) {
  if (value == null || Number.isNaN(Number(value))) return '—'
  return `${(Number(value) * 100).toFixed(1)}%`
}

function formatDateTime(value) {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value).slice(0, 19).replace('T', ' ')
  return date.toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
}

async function loadEvaluationData(silent = false) {
  if (!activeKb.value) return
  if (!silent) evalLoading.value = true
  evalError.value = ''
  try {
    const kbId = activeKb.value.id
    const [datasets, runs, metrics] = await Promise.all([
      evalDatasets.value.length ? Promise.resolve(evalDatasets.value) : getEvaluationDatasets(),
      listEvaluations(kbId),
      getKbMetrics(kbId, 20)
    ])
    evalDatasets.value = datasets || []
    if (!evalDataset.value && evalDatasets.value.length) {
      const preferred = evalDatasets.value.find((d) => d.id.includes('district-filter')) || evalDatasets.value[0]
      evalDataset.value = preferred.id
    }
    if (!evalModels.value.length) {
      try {
        const catalog = await getAvailableModels()
        evalModels.value = (catalog.providers || []).flatMap((provider) => provider.models || [])
        if (!evalModel.value) evalModel.value = catalog.defaultModel || evalModels.value[0]?.id || ''
      } catch { /* 模型清单失败不阻塞评测列表 */ }
    }
    evalRuns.value = runs || []
    kbMetrics.value = metrics || []
    if (evalDetailRunId.value && evalRuns.value.some((r) => r.id === evalDetailRunId.value)) {
      const current = evalRuns.value.find((r) => r.id === evalDetailRunId.value)
      if (current.status === 'COMPLETED' && (!evalDetail.value || evalDetail.value.status !== 'COMPLETED')) {
        getEvaluation(kbId, current.id).then((d) => { evalDetail.value = d }).catch(() => {})
      }
    }
    window.clearTimeout(evalPollTimer)
    if (evalRuns.value.some((r) => r.status === 'PENDING' || r.status === 'RUNNING')) {
      evalPollTimer = window.setTimeout(() => loadEvaluationData(true), 4000)
    }
  } catch (e) {
    if (!silent) evalError.value = messageOf(e, '加载评测数据失败')
  } finally {
    if (!silent) evalLoading.value = false
  }
}

async function startEvalRun() {
  if (!activeKb.value || !evalDataset.value) return
  evalStarting.value = true
  evalError.value = ''
  try {
    await startEvaluation(activeKb.value.id, {
      dataset: evalDataset.value,
      model: evalModel.value,
      asOf: evalAsOf.value || null
    })
    flash('评测任务已提交，完成后自动刷新')
    await loadEvaluationData()
  } catch (e) {
    evalError.value = messageOf(e, '提交评测失败')
  } finally {
    evalStarting.value = false
  }
}

async function openEvalDetail(run) {
  if (!activeKb.value) return
  evalDetailRunId.value = run.id
  evalDetailLoading.value = true
  evalDetail.value = null
  try {
    evalDetail.value = await getEvaluation(activeKb.value.id, run.id)
  } catch (e) {
    evalError.value = messageOf(e, '加载评测报告失败')
  } finally {
    evalDetailLoading.value = false
  }
}

function closeEvalDetail() {
  evalDetailRunId.value = ''
  evalDetail.value = null
}

function syncSettings() {
  const kb = activeKb.value
  if (!kb) return
  editName.value = kb.name
  editDesc.value = kb.description || ''
  editVisibility.value = kb.visibility
}

function openCreate() {
  if (!user.value) {
    error.value = '请先登录后再创建私有知识库'
    notice.value = ''
    return
  }
  createName.value = ''
  createDesc.value = ''
  showCreate.value = true
}

async function createKb() {
  if (!createName.value) return
  creating.value = true
  try {
    const created = await createKnowledgeBase({
      name: createName.value,
      description: createDesc.value,
      visibility: 'PRIVATE'
    })
    showCreate.value = false
    flash('私有知识库已创建')
    await refreshKbs()
    activeKbId.value = created.id
    activeTab.value = 'docs'
    docs.value = { items: [], total: 0, page: 1, size: 24, pages: 0 }
    syncSettings()
  } catch (e) {
    fail(e, '创建知识库失败')
  } finally {
    creating.value = false
  }
}

function openUpload() {
  if (!canEdit.value) {
    error.value = '需要登录并拥有 OWNER 或 EDITOR 权限后才能上传文档'
    notice.value = ''
    return
  }
  uploadFile.value = null
  uploadTitle.value = ''
  uploadError.value = ''
  dragOver.value = false
  showUpload.value = true
  if (fileInput.value) fileInput.value.value = ''
}

function closeUpload() {
  if (uploading.value) return
  showUpload.value = false
  uploadError.value = ''
}

function validateUploadFile(file) {
  if (!file) return '请选择要上传的文件'
  const name = String(file.name || '')
  const ext = name.includes('.') ? name.slice(name.lastIndexOf('.') + 1).toLowerCase() : ''
  if (!ALLOWED_UPLOAD_EXTENSIONS.includes(ext)) return '仅支持 txt、md、docx、pdf 文件'
  if (file.size > MAX_UPLOAD_BYTES) return '文件大小不能超过 20MB'
  if (file.size === 0) return '上传文件为空'
  return ''
}

function pickFile(file) {
  const problem = validateUploadFile(file)
  if (problem) {
    uploadError.value = problem
    uploadFile.value = null
    return
  }
  uploadError.value = ''
  uploadFile.value = file
  if (!uploadTitle.value) uploadTitle.value = ''
}

function onFileChange(event) {
  pickFile(event.target.files?.[0])
}

function onDrop(event) {
  dragOver.value = false
  if (uploading.value) return
  pickFile(event.dataTransfer?.files?.[0])
}

async function submitUpload() {
  if (!uploadFile.value || !activeKb.value) return
  if (!canEdit.value) {
    uploadError.value = '当前角色无上传权限'
    return
  }
  uploading.value = true
  uploadError.value = ''
  try {
    const result = await uploadKnowledgeDocument(activeKb.value.id, uploadFile.value, uploadTitle.value)
    showUpload.value = false
    uploading.value = false
    flash(result.duplicate
      ? (result.status === 'COMPLETED' ? '知识库中已存在相同文件，已复用原文档' : `该文件已在队列中（${statusMeta(result.status).label}）`)
      : `已提交解析任务「${result.title}」，完成后自动更新文档状态`)
    await refreshKbs()
    activeTab.value = 'docs'
    clearDocFilters()
    await loadDocs()
  } catch (e) {
    uploadError.value = messageOf(e, '上传失败，请稍后重试')
  } finally {
    uploading.value = false
  }
}

async function saveSettings() {
  const kb = activeKb.value
  if (!kb) return
  saving.value = true
  try {
    await updateKnowledgeBase(kb.id, {
      name: editName.value,
      description: editDesc.value,
      visibility: kb.isDefault ? 'PUBLIC' : editVisibility.value
    })
    await refreshKbs()
    flash('设置已保存')
  } catch (e) {
    fail(e, '保存失败')
  } finally {
    saving.value = false
  }
}

async function removeActiveKb() {
  const kb = activeKb.value
  if (!kb) return
  if (!window.confirm(`确定删除知识库“${kb.name}”吗？该操作会清理库内文档与向量，不可恢复。`)) return
  deleting.value = true
  try {
    await deleteKnowledgeBase(kb.id)
    selectedIds.value = selectedIds.value.filter((id) => id !== kb.id)
    setSelectedKbIds(selectedIds.value)
    activeKbId.value = ''
    flash('知识库已删除')
    await init()
  } catch (e) {
    fail(e, '删除失败')
  } finally {
    deleting.value = false
  }
}

async function loadMembers(kbId) {
  if (!kbId) return
  membersLoading.value = true
  try {
    members.value = await listKbMembers(kbId)
  } catch (e) {
    fail(e, '成员加载失败')
    members.value = []
  } finally {
    membersLoading.value = false
  }
}

async function addMember() {
  const kb = activeKb.value
  if (!kb || !newMemberId.value) return
  memberBusy.value = 'add'
  try {
    await addKbMember(kb.id, { userId: newMemberId.value, role: newMemberRole.value })
    newMemberId.value = ''
    flash('成员已添加')
    await loadMembers(kb.id)
  } catch (e) {
    fail(e, '添加成员失败')
  } finally {
    memberBusy.value = ''
  }
}

async function changeMemberRole(userId, role) {
  const kb = activeKb.value
  if (!kb) return
  memberBusy.value = userId
  try {
    await updateKbMember(kb.id, userId, { role })
    flash('成员角色已更新')
  } catch (e) {
    fail(e, '更新成员角色失败')
  } finally {
    memberBusy.value = ''
    await loadMembers(kb.id)
  }
}

async function removeMember(userId) {
  const kb = activeKb.value
  if (!kb) return
  if (!window.confirm('确定移除该成员吗？')) return
  memberBusy.value = userId
  try {
    await removeKbMember(kb.id, userId)
    flash('成员已移除')
    await loadMembers(kb.id)
  } catch (e) {
    fail(e, '移除成员失败')
  } finally {
    memberBusy.value = ''
  }
}

async function reparseDocument(doc) {
  if (!activeKb.value || !doc.editable) return
  docActionBusy.value = doc.documentId
  try {
    await reparseKnowledgeDocument(activeKb.value.id, doc.documentId)
    flash('已提交重新解析任务')
    await refreshKbs()
    await loadDocs()
  } catch (e) {
    fail(e, '提交重新解析失败')
  } finally {
    docActionBusy.value = ''
  }
}

async function cancelDocument(doc) {
  if (!activeKb.value || !doc.editable) return
  docActionBusy.value = doc.documentId
  try {
    await cancelKnowledgeDocument(activeKb.value.id, doc.documentId)
    flash('已取消文档处理')
    await refreshKbs()
    await loadDocs()
  } catch (e) {
    fail(e, '取消文档失败')
  } finally {
    docActionBusy.value = ''
  }
}

async function deleteDocument(doc) {
  if (!activeKb.value || !doc.editable) return
  if (!window.confirm(`确定删除文档「${doc.title}」吗？该操作会清理其分块、向量与原始文件，不可恢复。`)) return
  docActionBusy.value = doc.documentId
  try {
    await deleteKnowledgeDocument(activeKb.value.id, doc.documentId)
    batchSelectedIds.value = batchSelectedIds.value.filter((id) => id !== doc.documentId)
    flash('文档已删除')
    await refreshKbs()
    await loadDocs()
  } catch (e) {
    fail(e, '删除文档失败')
  } finally {
    docActionBusy.value = ''
  }
}

function toggleBatchMode() {
  batchMode.value = !batchMode.value
  batchSelectedIds.value = []
}

function toggleBatchDoc(documentId) {
  batchSelectedIds.value = batchSelectedIds.value.includes(documentId)
    ? batchSelectedIds.value.filter((id) => id !== documentId)
    : [...batchSelectedIds.value, documentId]
}

const allSelectableInPage = computed(() => {
  const editable = (docs.value.items || []).filter((doc) => doc.editable)
  return editable.length > 0 && editable.every((doc) => batchSelectedIds.value.includes(doc.documentId))
})

function toggleSelectAllDocs() {
  const editable = (docs.value.items || []).filter((doc) => doc.editable).map((doc) => doc.documentId)
  batchSelectedIds.value = allSelectableInPage.value
    ? []
    : editable
}

async function batchAction(action) {
  if (!activeKb.value || !batchSelectedIds.value.length) return
  if (action === 'delete' && !window.confirm(`确定删除选中的 ${batchSelectedIds.value.length} 个文档吗？`)) return
  docActionBusy.value = 'batch-' + action
  try {
    const result = await batchKnowledgeDocuments(activeKb.value.id, action, batchSelectedIds.value)
    const ok = result.succeeded?.length || 0
    const failed = result.failed?.length || 0
    flash(failed ? `已处理 ${ok} 个文档，${failed} 个失败（${result.failed[0]?.message || '部分文档不可操作'}）` : `已处理 ${ok} 个文档`)
    batchSelectedIds.value = []
    await refreshKbs()
    await loadDocs()
  } catch (e) {
    fail(e, '批量操作失败')
  } finally {
    docActionBusy.value = ''
  }
}

async function reparseFromDetail() {
  if (!detail.value) return
  const doc = detail.value
  await reparseDocument(doc)
  await reloadDetail()
}

async function deleteFromDetail() {
  if (!detail.value) return
  const doc = detail.value
  await deleteDocument(doc)
  if (detailOpen.value && !document.querySelector('.doc-card')) closeDetail()
  else if (detail.value?.documentId === doc.documentId) {
    // deleteDocument 内部 reload 后若文档已删除，关闭抽屉
    try {
      await getKnowledgeDocument(activeKb.value.id, doc.documentId)
    } catch { closeDetail() }
  }
}

async function openDetail(doc) {
  if (!activeKb.value) return
  detailOpen.value = true
  detailLoading.value = true
  detail.value = null
  detailError.value = ''
  detailChunkPage.value = 1
  editingChunkId.value = ''
  revisionsOpenId.value = ''
  revisions.value = []
  try {
    const [info, chunkPage] = await Promise.all([
      getKnowledgeDocument(activeKb.value.id, doc.documentId),
      listDocumentChunks(activeKb.value.id, doc.documentId, { page: 1, size: 50 })
    ])
    detail.value = info
    detailChunks.value = chunkPage
  } catch (e) {
    detailError.value = messageOf(e, '加载文档详情失败')
  } finally {
    detailLoading.value = false
  }
}

async function reloadDetail() {
  if (!activeKb.value || !detail.value) return
  const docId = detail.value.documentId
  try {
    const [info, chunkPage] = await Promise.all([
      getKnowledgeDocument(activeKb.value.id, docId),
      listDocumentChunks(activeKb.value.id, docId, { page: detailChunkPage.value, size: 50 })
    ])
    detail.value = info
    detailChunks.value = chunkPage
  } catch (e) {
    detailError.value = messageOf(e, '刷新文档详情失败')
  }
}

async function loadDetailChunkPage(page) {
  if (!activeKb.value || !detail.value) return
  detailChunkPage.value = page
  chunksLoading.value = true
  try {
    detailChunks.value = await listDocumentChunks(activeKb.value.id, detail.value.documentId, { page, size: 50 })
    revisionsOpenId.value = ''
    revisions.value = []
  } catch (e) {
    fail(e, '加载分块失败')
  } finally {
    chunksLoading.value = false
  }
}

function closeDetail() {
  detailOpen.value = false
  editingChunkId.value = ''
  revisionsOpenId.value = ''
  revisions.value = []
}

function startEditChunk(chunk) {
  editingChunkId.value = chunk.id
  editChunkText.value = chunk.text
  editChunkNote.value = ''
}

function cancelEditChunk() {
  editingChunkId.value = ''
  editChunkText.value = ''
  editChunkNote.value = ''
}

async function saveChunk(chunk) {
  if (!activeKb.value || !detail.value) return
  chunkBusy.value = chunk.id
  detailError.value = ''
  try {
    await updateDocumentChunk(activeKb.value.id, detail.value.documentId, chunk.id, {
      text: editChunkText.value,
      expectedRevision: chunk.contentRevision,
      note: editChunkNote.value
    })
    editingChunkId.value = ''
    flash('分块已保存，向量索引已重建')
  } catch (e) {
    const msg = messageOf(e, '保存分块失败')
    detailError.value = msg
    fail(e, '保存分块失败')
  } finally {
    chunkBusy.value = ''
    await reloadDetail()
  }
}

async function toggleChunkEnabled(chunk) {
  if (!activeKb.value || !detail.value) return
  chunkBusy.value = chunk.id
  detailError.value = ''
  try {
    await updateDocumentChunk(activeKb.value.id, detail.value.documentId, chunk.id, {
      isEnabled: !chunk.isEnabled,
      expectedRevision: chunk.contentRevision
    })
    flash(chunk.isEnabled ? '分块已禁用，不再参与检索' : '分块已启用并重建索引')
  } catch (e) {
    detailError.value = messageOf(e, '更新分块状态失败')
    fail(e, '更新分块状态失败')
  } finally {
    chunkBusy.value = ''
    await reloadDetail()
  }
}

async function toggleRevisions(chunk) {
  if (revisionsOpenId.value === chunk.id) {
    revisionsOpenId.value = ''
    revisions.value = []
    return
  }
  if (!activeKb.value || !detail.value) return
  revisionsOpenId.value = chunk.id
  revisionsLoading.value = true
  try {
    revisions.value = await listChunkRevisions(activeKb.value.id, detail.value.documentId, chunk.id)
  } catch (e) {
    fail(e, '加载历史版本失败')
    revisions.value = []
  } finally {
    revisionsLoading.value = false
  }
}

async function revertChunk(chunk, revision) {
  if (!activeKb.value || !detail.value) return
  if (!window.confirm(`确定将分块回滚到版本 r${revision.revision} 吗？当前内容会保存为新版本。`)) return
  chunkBusy.value = chunk.id
  detailError.value = ''
  try {
    await revertDocumentChunk(activeKb.value.id, detail.value.documentId, chunk.id, {
      revision: revision.revision,
      expectedRevision: chunk.contentRevision
    })
    revisionsOpenId.value = ''
    revisions.value = []
    flash(`已回滚到版本 r${revision.revision} 并重建索引`)
  } catch (e) {
    detailError.value = messageOf(e, '回滚失败')
    fail(e, '回滚失败')
  } finally {
    chunkBusy.value = ''
    await reloadDetail()
  }
}

async function previewDetail() {
  if (!detail.value) return
  const doc = detail.value
  closeDetail()
  await openPreview(doc)
}

async function openPreview(doc) {
  if (isActiveDoc(doc)) {
    flash('文档尚未完成解析，暂时无法预览')
    return
  }
  if (doc.status !== 'COMPLETED' || !doc.versionId) {
    flash(doc.errorMessage || '文档当前状态无法预览')
    return
  }
  previewOpen.value = true
  previewLoading.value = true
  preview.value = null
  previewError.value = ''
  previewTitle.value = doc.title
  previewMeta.value = doc
  try {
    preview.value = await getDocumentPreview(doc.versionId)
  } catch (e) {
    previewError.value = messageOf(e, '加载原文失败')
  } finally {
    previewLoading.value = false
  }
}

function closePreview() {
  previewOpen.value = false
  preview.value = null
}

function onKeydown(e) {
  if (e.key !== 'Escape') return
  if (previewOpen.value) closePreview()
  else if (detailOpen.value) closeDetail()
  else if (showUpload.value) closeUpload()
  else if (showCreate.value) showCreate.value = false
}

onMounted(() => {
  window.addEventListener('keydown', onKeydown)
  init()
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  window.clearTimeout(searchTimer)
  window.clearTimeout(pollTimer)
  window.clearTimeout(evalPollTimer)
  window.clearTimeout(flash.timer)
})
</script>

<style scoped>
.kb-page {
  min-height: 100%;
  background: #fff;
  display: flex;
  flex-direction: column;
  color: #1e293b;
}
.kb-breadcrumb {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 14px 22px 0;
  font-size: 14px;
  color: #64748b;
}
.kb-breadcrumb strong { color: #1e293b; font-weight: 600; }
.kb-breadcrumb .sep { color: #94a3b8; }
.site-header {
  position: sticky;
  top: 0;
  z-index: 50;
  background: rgba(255, 255, 255, 0.92);
  backdrop-filter: blur(12px);
  border-bottom: 1px solid #e5e9f1;
}
.header-inner {
  max-width: 1100px;
  margin: 0 auto;
  padding: 14px 24px;
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  text-decoration: none;
}
.brand-logo {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  object-fit: cover;
  display: block;
}
.brand-name {
  font-size: 16px;
  font-weight: 600;
  color: #1e293b;
}
.site-nav {
  display: flex;
  align-items: center;
  gap: 24px;
}
.nav-link {
  font-size: 14px;
  color: #64748b;
  text-decoration: none;
  transition: color 0.15s;
}
.nav-link:hover,
.nav-link.active {
  color: #2563eb;
  font-weight: 500;
}
.nav-start-btn {
  padding: 7px 16px;
  border-radius: 9px;
  background: #2563eb;
  border: 1px solid #2563eb;
  color: #fff;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.15s ease;
}
.nav-start-btn:hover {
  background: #1d4ed8;
  border-color: #1d4ed8;
}
.kb-hero {
  text-align: center;
  padding: 38px 24px 24px;
  max-width: 720px;
  margin: 0 auto;
}
.hero-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 12px;
  border-radius: 100px;
  background: #eaf1ff;
  border: 1px solid #dbe7ff;
  color: #2563eb;
  font-size: 12px;
  margin-bottom: 16px;
}
.hero-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #2563eb;
}
.hero-title {
  font-size: clamp(1.6rem, 3.2vw, 2.1rem);
  font-weight: 700;
  margin: 0 0 12px;
  line-height: 1.3;
  letter-spacing: -0.02em;
  color: #1e293b;
}
.hero-subtitle {
  font-size: 0.95rem;
  color: #64748b;
  line-height: 1.8;
  margin: 0;
}
.kb-workspace {
  width: 100%;
  padding: 16px 22px 40px;
  display: flex;
  gap: 18px;
  align-items: flex-start;
}
.kb-side-panel {
  width: 240px;
  flex: 0 0 240px;
  background: #f8f9fc;
  border: 1px solid #e5e9f1;
  border-radius: 14px;
  padding: 14px;
  position: sticky;
  top: 12px;
}
.side-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 4px 8px;
}
.side-head h2 {
  font-size: 13px;
  font-weight: 600;
  color: #475569;
}
.side-add {
  border: 1px solid #dbe7ff;
  background: #fff;
  color: #2563eb;
  border-radius: 7px;
  padding: 3px 8px;
  font-size: 12px;
}
.side-add:hover { background: #eff6ff; }
.tiny-link { border: none; background: transparent; color: #2563eb; font-size: 12px; padding: 0; }
.kb-list { display: flex; flex-direction: column; gap: 3px; }
.kb-list-item {
  display: flex;
  align-items: center;
  gap: 7px;
  width: 100%;
  border: none;
  background: transparent;
  border-radius: 8px;
  padding: 8px;
  font-size: 13px;
  color: #334155;
  text-align: left;
}
.kb-list-item:hover { background: #eef2f8; }
.kb-list-item.active { background: #eaf1ff; color: #2563eb; font-weight: 600; }
.kb-dot { width: 7px; height: 7px; border-radius: 50%; background: #2563eb; flex: 0 0 7px; }
.kb-dot.private { background: #f59e0b; }
.kb-list-name { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.kb-list-count { font-size: 11px; color: #94a3b8; }
.side-empty { padding: 4px 8px; color: #94a3b8; font-size: 12px; }
.side-divider { height: 1px; background: #e5e9f1; margin: 12px 0; }
.scope-chips { display: flex; flex-wrap: wrap; gap: 5px; padding: 0 4px; }
.scope-chip { display: inline-flex; align-items: center; gap: 4px; background: #eaf1ff; color: #2563eb; font-size: 11px; border-radius: 999px; padding: 3px 7px; max-width: 100%; }
.scope-chip button { border: none; background: transparent; color: #2563eb; padding: 0 1px; font-size: 12px; line-height: 1; }
.scope-hint { padding: 0 4px; color: #94a3b8; font-size: 12px; line-height: 1.6; }
.side-account { display: flex; align-items: center; gap: 9px; margin-top: 14px; padding: 12px 4px 0; border-top: 1px solid #e5e9f1; }
.avatar { width: 30px; height: 30px; border-radius: 50%; background: #2563eb; color: #fff; display: grid; place-items: center; font-weight: 600; font-size: 12px; flex: 0 0 30px; }
.avatar.guest { background: #cbd5e1; color: #475569; }
.account-info { display: flex; flex-direction: column; min-width: 0; font-size: 12px; }
.account-info strong { font-size: 13px; color: #1e293b; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.account-info span, .login-link { color: #64748b; font-size: 11px; }
.login-link { color: #2563eb; }
.kb-main { flex: 1; min-width: 0; }
.alert { margin: 0 0 14px; padding: 9px 12px; border-radius: 10px; font-size: 13px; }
.alert.error { background: #fef2f2; color: #b91c1c; border: 1px solid #fecaca; }
.alert.notice { background: #ecfdf5; color: #047857; border: 1px solid #a7f3d0; }
.kb-head-panel {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 18px;
  padding: 16px 18px;
  border: 1px solid #e5e9f1;
  border-radius: 14px;
  background: #fff;
  margin-bottom: 14px;
}
.kb-title-line { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 5px; }
.kb-title-line h1 { font-size: 19px; letter-spacing: -0.01em; }
.tag { display: inline-flex; align-items: center; padding: 2px 8px; border-radius: 999px; font-size: 11px; font-weight: 500; }
.tag-public { background: #eaf1ff; color: #2563eb; }
.tag-private { background: #fff7ed; color: #c2410c; }
.tag-default { background: #f1f5f9; color: #475569; }
.tag-role { background: #f8fafc; color: #64748b; border: 1px solid #e5e9f1; }
.kb-desc { color: #64748b; font-size: 13px; line-height: 1.7; }
.kb-head-meta { display: flex; gap: 14px; flex-wrap: wrap; margin-top: 8px; color: #64748b; font-size: 12px; }
.scope-toggle { border: 1px solid #cbd5e1; background: #fff; color: #334155; border-radius: 9px; padding: 8px 13px; font-size: 13px; white-space: nowrap; flex: 0 0 auto; }
.scope-toggle:hover { border-color: #93c5fd; color: #2563eb; }
.scope-toggle.on { background: #eaf1ff; border-color: #bfd7ff; color: #2563eb; font-weight: 500; }
.kb-tabs { display: flex; gap: 4px; border-bottom: 1px solid #e5e9f1; margin-bottom: 14px; }
.kb-tabs button { border: none; background: transparent; padding: 9px 16px; font-size: 14px; color: #64748b; border-bottom: 2px solid transparent; margin-bottom: -1px; }
.kb-tabs button:hover { color: #1e293b; }
.kb-tabs button.active { color: #2563eb; border-bottom-color: #2563eb; font-weight: 600; }
.doc-toolbar { display: flex; align-items: center; gap: 9px; flex-wrap: wrap; margin-bottom: 14px; }
.search-box { flex: 1; min-width: 220px; display: flex; align-items: center; gap: 8px; height: 38px; padding: 0 12px; border: 1px solid #dbe3ed; border-radius: 10px; background: #fff; }
.search-box:focus-within { border-color: #60a5fa; box-shadow: 0 0 0 3px rgba(96, 165, 250, 0.15); }
.search-ico { color: #94a3b8; font-size: 16px; }
.search-box input { flex: 1; border: none; outline: none; background: transparent; font-size: 13px; color: #1e293b; min-width: 0; }
.tool-select, .tool-input { height: 38px; border: 1px solid #dbe3ed; border-radius: 9px; background: #fff; padding: 0 10px; font-size: 13px; color: #1e293b; outline: none; }
.tool-select:focus, .tool-input:focus { border-color: #60a5fa; box-shadow: 0 0 0 3px rgba(96, 165, 250, 0.15); }
.tool-input:disabled, .tool-select:disabled { background: #f8fafc; color: #64748b; }
.textarea { height: auto; padding: 8px 10px; resize: vertical; line-height: 1.6; font-family: inherit; }
.view-switch { display: flex; border: 1px solid #dbe3ed; border-radius: 9px; overflow: hidden; background: #fff; }
.view-switch button { border: none; background: transparent; width: 36px; height: 38px; color: #64748b; font-size: 15px; }
.view-switch button.active { background: #eaf1ff; color: #2563eb; }
.ghost-btn { height: 38px; border: 1px solid #dbe3ed; border-radius: 9px; background: #fff; color: #334155; padding: 0 12px; font-size: 13px; }
.ghost-btn:hover { border-color: #93c5fd; color: #2563eb; }
.ghost-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.ghost-btn.danger { color: #b91c1c; border-color: #fecaca; }
.ghost-btn.danger:hover { background: #fef2f2; }
.primary-btn { height: 38px; border: none; border-radius: 9px; background: #2563eb; color: #fff; padding: 0 14px; font-size: 13px; font-weight: 500; }
.primary-btn:hover { background: #1d4ed8; }
.primary-btn:disabled { opacity: 0.55; cursor: not-allowed; }
.doc-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(250px, 1fr)); gap: 14px; }
.doc-grid.list { grid-template-columns: 1fr; gap: 8px; }
.doc-card { background: #fff; border: 1px solid #e5e9f1; border-radius: 12px; padding: 14px; cursor: pointer; transition: border-color 0.15s, box-shadow 0.15s; display: flex; flex-direction: column; min-height: 146px; }
.doc-card:hover { border-color: #bfd7ff; box-shadow: 0 8px 22px rgba(37, 99, 235, 0.07); }
.doc-grid.list .doc-card { min-height: 0; display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px 16px; align-items: center; padding: 11px 14px; }
.doc-card-top { display: flex; gap: 10px; align-items: flex-start; min-width: 0; }
.file-badge { flex: 0 0 auto; width: 34px; height: 34px; border-radius: 8px; display: grid; place-items: center; font-size: 9px; font-weight: 700; letter-spacing: 0.02em; color: #fff; }
.file-badge.pdf { background: #ef4444; }
.file-badge.doc { background: #2563eb; }
.file-badge.xls { background: #16a34a; }
.file-badge.pol { background: #f59e0b; }
.file-badge.html { background: #64748b; }
.doc-card-heading { min-width: 0; flex: 1; }
.doc-card h3 { font-size: 13px; line-height: 1.5; font-weight: 600; color: #1e293b; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.doc-tags { display: flex; gap: 4px; flex-wrap: wrap; margin-top: 5px; }
.mini-tag { font-size: 10px; padding: 1px 6px; border-radius: 4px; background: #f1f5f9; color: #64748b; white-space: nowrap; }
.doc-snippet { margin: 10px 0 12px; color: #64748b; font-size: 12px; line-height: 1.65; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; flex: 1; }
.doc-grid.list .doc-snippet { margin: 0; -webkit-line-clamp: 1; flex: none; grid-column: 1; }
.doc-card-foot { display: flex; justify-content: space-between; color: #94a3b8; font-size: 11px; border-top: 1px solid #f1f5f9; padding-top: 8px; }
.doc-grid.list .doc-card-foot { border-top: none; padding-top: 0; flex-direction: column; align-items: flex-end; grid-row: 1 / span 2; grid-column: 2; gap: 2px; }
.doc-loading, .blank-state { padding: 46px 18px; text-align: center; color: #64748b; font-size: 14px; }
.blank-state.compact { padding: 18px; }
.pager { display: flex; align-items: center; justify-content: center; gap: 14px; margin-top: 18px; color: #64748b; font-size: 12px; }
.tab-panel { background: #fff; border: 1px solid #e5e9f1; border-radius: 14px; padding: 18px; }
.panel-head { display: flex; justify-content: space-between; gap: 16px; align-items: flex-start; margin-bottom: 12px; }
.panel-head h2 { font-size: 15px; }
.muted { color: #64748b; font-size: 12px; line-height: 1.7; }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 11px; }
.member-row { display: flex; align-items: center; gap: 10px; padding: 9px 0; border-top: 1px solid #f1f5f9; flex-wrap: wrap; }
.member-id { flex: 1; min-width: 240px; word-break: break-all; color: #334155; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 12px; }
.add-member-row { display: flex; gap: 8px; flex-wrap: wrap; margin-top: 12px; padding-top: 12px; border-top: 1px solid #f1f5f9; }
.add-member-row .tool-input { flex: 1; min-width: 220px; }
.settings-form { display: flex; flex-direction: column; gap: 14px; max-width: 680px; }
.settings-form label { display: flex; flex-direction: column; gap: 6px; font-size: 12px; color: #475569; font-weight: 600; }
.settings-form .tool-input, .settings-form .tool-select { width: 100%; }
.settings-actions { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.modal-mask { position: fixed; inset: 0; z-index: 100; background: rgba(15, 23, 42, 0.32); display: grid; place-items: center; padding: 24px; backdrop-filter: blur(2px); }
.modal-mask.right { justify-items: end; padding: 0; }
.modal-card { width: min(500px, 100%); background: #fff; border-radius: 16px; padding: 20px; box-shadow: 0 24px 80px rgba(15, 23, 42, 0.22); display: flex; flex-direction: column; gap: 12px; }
.modal-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; margin-bottom: 4px; }
.modal-head h2 { font-size: 16px; line-height: 1.5; overflow: hidden; text-overflow: ellipsis; }
.icon-btn { border: none; background: #f1f5f9; color: #475569; width: 28px; height: 28px; border-radius: 50%; font-size: 17px; line-height: 1; flex: 0 0 28px; }
.icon-btn:hover { background: #e2e8f0; color: #1e293b; }
.icon-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.field { display: flex; flex-direction: column; gap: 6px; font-size: 12px; font-weight: 600; color: #475569; }
.field .tool-input { width: 100%; font-weight: 400; }
.modal-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 4px; }
.upload-drop { position: relative; border: 1.5px dashed #cbd5e1; border-radius: 12px; background: #f8fafc; padding: 24px 16px; text-align: center; transition: border-color 0.15s, background 0.15s; }
.upload-drop:hover, .upload-drop.over { border-color: #2563eb; background: #eaf1ff; }
.file-input { position: absolute; inset: 0; width: 100%; height: 100%; opacity: 0; cursor: pointer; }
.file-input:disabled { cursor: wait; }
.upload-placeholder { display: flex; flex-direction: column; gap: 6px; font-size: 13px; color: #475569; pointer-events: none; }
.upload-placeholder strong { color: #1e293b; font-size: 14px; word-break: break-all; }
.upload-placeholder span { color: #64748b; font-size: 12px; }
.preview-drawer { width: min(720px, 100vw); height: 100vh; background: #fff; padding: 20px 22px; overflow: hidden; display: flex; flex-direction: column; box-shadow: -18px 0 60px rgba(15, 23, 42, 0.18); }
.preview-meta { display: flex; flex-wrap: wrap; gap: 8px 14px; align-items: center; padding: 8px 0 12px; border-bottom: 1px solid #e5e9f1; font-size: 12px; color: #64748b; }
.preview-meta a { color: #2563eb; }
.preview-body { flex: 1; overflow-y: auto; padding: 14px 2px 20px; }
.preview-block { white-space: pre-wrap; font-size: 13.5px; line-height: 1.9; color: #1e293b; margin-bottom: 10px; }
@media (max-width: 860px) {
  .header-inner { padding: 12px 16px; }
  .site-nav { gap: 14px; }
  .kb-workspace { flex-direction: column; padding: 12px 16px 40px; }
  .kb-side-panel { width: 100%; flex: none; position: static; }
  .kb-list { flex-direction: row; overflow-x: auto; }
  .kb-list-item { width: auto; white-space: nowrap; }
  .kb-head-panel { flex-direction: column; gap: 10px; }
  .doc-grid { grid-template-columns: 1fr; }
}
@media (max-width: 560px) {
  .site-nav .nav-link { display: none; }
  .hero-title { font-size: 1.5rem; }
}

.status-tag { display:inline-flex; align-items:center; gap:4px; font-size:10px; padding:1px 6px; border-radius:4px; white-space:nowrap; }
.status-completed { background:#ecfdf5; color:#047857; }
.status-pending { background:#fef3c7; color:#b45309; }
.status-processing { background:#eaf1ff; color:#2563eb; }
.status-failed { background:#fef2f2; color:#b91c1c; }
.status-cancelled { background:#f1f5f9; color:#64748b; }
.status-dot { width:6px; height:6px; border-radius:50%; background:currentColor; animation:kbPulse 1.2s ease-in-out infinite; }
@keyframes kbPulse { 0%,100% { opacity:1; } 50% { opacity:.25; } }
.doc-card.selected { border-color:#2563eb; background:#f8fbff; }
.doc-card.uploading { border-style:dashed; }
.doc-error { color:#b91c1c; font-size:11px; line-height:1.5; margin:0 0 8px; display:-webkit-box; -webkit-line-clamp:2; -webkit-box-orient:vertical; overflow:hidden; }
.doc-foot-right { display:flex; align-items:center; gap:6px; }
.card-action { border:none; background:transparent; color:#2563eb; font-size:11px; padding:0 2px; }
.card-action:hover { text-decoration:underline; }
.card-action.danger { color:#b91c1c; }
.card-action:disabled { opacity:.5; cursor:not-allowed; }
.batch-check { flex:0 0 18px; width:18px; height:18px; border:1px solid #cbd5e1; border-radius:4px; background:#fff; color:#fff; font-size:11px; display:grid; place-items:center; padding:0; margin-top:8px; }
.batch-check[aria-checked="true"] { background:#2563eb; border-color:#2563eb; }
.batch-check:disabled { opacity:.4; cursor:not-allowed; }
.batch-bar { display:flex; align-items:center; justify-content:space-between; gap:12px; flex-wrap:wrap; padding:9px 12px; margin-bottom:12px; border:1px solid #dbe7ff; border-radius:10px; background:#f8fbff; font-size:12.5px; color:#475569; }
.batch-all { display:flex; align-items:center; gap:7px; }
.batch-all input { accent-color:#2563eb; }
.batch-actions { display:flex; gap:8px; }
.batch-actions .ghost-btn { height:32px; }
.ghost-btn.active { background:#eaf1ff; border-color:#bfd7ff; color:#2563eb; }
.clear-filter-btn { margin-left:10px; height:30px; }

.detail-drawer { width: min(780px, 100vw); height: 100vh; background: #fff; padding: 20px 22px; overflow-y: auto; box-shadow: -18px 0 60px rgba(15, 23, 42, 0.18); display: flex; flex-direction: column; }
.detail-meta-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px 16px; padding: 10px 0 12px; border-bottom: 1px solid #eef2f7; }
.detail-meta-grid > div { display: flex; gap: 8px; font-size: 12px; line-height: 1.6; }
.detail-meta-grid span { color: #94a3b8; flex: 0 0 62px; }
.detail-meta-grid strong { color: #334155; font-weight: 500; word-break: break-word; }
.detail-actions { display: flex; gap: 8px; flex-wrap: wrap; padding: 10px 0; }
.detail-actions .ghost-btn { height: 32px; }
.detail-error { margin: 8px 0 0; }
.chunk-toolbar { display: flex; align-items: baseline; justify-content: space-between; gap: 10px; margin: 8px 0 10px; }
.chunk-toolbar h3 { font-size: 14px; }
.chunk-list { display: flex; flex-direction: column; gap: 10px; }
.chunk-card { border: 1px solid #e5e9f1; border-radius: 10px; padding: 10px 12px; background: #fff; }
.chunk-card.disabled { background: #f8fafc; opacity: .85; }
.chunk-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 8px; flex-wrap: wrap; margin-bottom: 6px; }
.chunk-head-left { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
.chunk-actions { display: flex; gap: 8px; }
.chunk-context { font-size: 11px; color: #64748b; margin-bottom: 4px; }
.chunk-text { white-space: pre-wrap; font-size: 13px; line-height: 1.75; color: #1e293b; margin: 4px 0 0; word-break: break-word; }
.chunk-editor { width: 100%; margin-top: 6px; font-size: 13px; line-height: 1.7; }
.chunk-note { width: 100%; margin-top: 6px; height: 34px; }
.chunk-edit-actions { display: flex; gap: 8px; margin-top: 8px; }
.chunk-edit-actions .primary-btn, .chunk-edit-actions .ghost-btn { height: 32px; }
.revision-panel { margin-top: 10px; border-top: 1px dashed #e2e8f0; padding-top: 8px; display: flex; flex-direction: column; gap: 8px; }
.revision-row { background: #f8fafc; border-radius: 8px; padding: 8px 10px; }
.revision-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 4px; }
.revision-text { white-space: pre-wrap; font-size: 12px; line-height: 1.65; color: #475569; margin: 0; max-height: 110px; overflow: auto; }

.eval-form { display: flex; gap: 10px; align-items: flex-end; flex-wrap: wrap; margin-bottom: 12px; }
.eval-form label { display: flex; flex-direction: column; gap: 5px; font-size: 12px; color: #475569; font-weight: 600; }
.eval-form .tool-select, .eval-form .tool-input { min-width: 150px; }
.eval-section-head { display: flex; align-items: baseline; justify-content: space-between; margin: 16px 0 8px; }
.eval-section-head h3 { font-size: 14px; }
.eval-runs { display: flex; flex-direction: column; gap: 8px; }
.eval-run-card { border: 1px solid #e5e9f1; border-radius: 10px; padding: 10px 12px; }
.eval-run-head { display: flex; justify-content: space-between; gap: 10px; align-items: center; flex-wrap: wrap; }
.eval-run-title { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; font-size: 13px; }
.eval-run-meta { display: flex; gap: 12px; flex-wrap: wrap; margin-top: 6px; font-size: 12px; color: #64748b; }
.ghost-btn.small { height: 30px; padding: 0 10px; font-size: 12px; }
.eval-detail-panel { margin-top: 12px; border: 1px solid #dbe7ff; border-radius: 10px; padding: 12px; background: #f8fbff; }
.eval-metric-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px 14px; margin-bottom: 10px; }
.eval-metric-grid > div { display: flex; flex-direction: column; gap: 2px; font-size: 12px; }
.eval-metric-grid span { color: #64748b; }
.eval-metric-grid strong { color: #1e293b; }
.eval-report-table { display: flex; flex-direction: column; border: 1px solid #e5e9f1; border-radius: 10px; overflow: hidden; background: #fff; }
.eval-report-row { display: grid; grid-template-columns: 1.2fr .55fr .7fr .65fr .75fr .7fr 1.8fr; gap: 8px; padding: 8px 10px; border-top: 1px solid #f1f5f9; font-size: 12px; align-items: start; }
.eval-report-row.metric-row { grid-template-columns: 1fr 1.2fr .9fr .7fr 1fr 1.4fr; }
.eval-report-row.head { background: #f8fafc; font-weight: 600; color: #475569; border-top: none; }
.eval-difficulty-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; margin-bottom: 12px; }
.eval-difficulty-card { display: flex; flex-direction: column; gap: 4px; padding: 10px 12px; border: 1px solid #e5e9f1; border-radius: 10px; background: #f8fafc; font-size: 12px; }
.difficulty-head { display: flex; align-items: center; gap: 8px; }
.difficulty-tag { display: inline-flex; align-items: center; justify-content: center; padding: 1px 7px; border-radius: 999px; font-size: 11px; font-weight: 600; white-space: nowrap; }
.difficulty-easy { background: #e8f7ee; color: #227245; }
.difficulty-medium { background: #fff4e5; color: #9a5b13; }
.difficulty-hard { background: #fdecec; color: #b23a3a; }
.eval-answer summary { cursor: pointer; color: #2563eb; font-size: 12px; }
.eval-answer pre { white-space: pre-wrap; word-break: break-word; background: #f8fafc; border-radius: 6px; padding: 8px; font-size: 11px; max-height: 260px; overflow: auto; margin: 6px 0 4px; }
.mono { word-break: break-all; }
@media (max-width: 860px) { .eval-metric-grid, .eval-difficulty-grid { grid-template-columns: 1fr 1fr; } .eval-report-table { overflow-x: auto; } .eval-report-row { min-width: 720px; } }
</style>
