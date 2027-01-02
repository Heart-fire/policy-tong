<template>
  <div class="chat-shell" :class="{ 'sidebar-collapsed': sidebarCollapsed }" :style="shellStyle">
    <Transition name="chat-fade">
      <button
        v-if="sidebarOpen"
        class="sidebar-scrim"
        aria-label="关闭会话导航"
        @click="sidebarOpen = false"
      ></button>
    </Transition>
    <div class="sidebar-track">
    <aside
      id="policy-chat-sidebar"
      class="sidebar"
      :class="{ 'is-open': sidebarOpen }"
      :inert="sidebarCollapsed && !sidebarOpen"
      aria-label="会话导航"
    >
      <div class="sidebar-brand">
        <button type="button" class="brand" aria-label="政策通，新建对话" @click="handleNewChat">
          <img class="brand-logo" src="/logo.svg" alt="" />
          <strong>政策通</strong>
        </button>
        <ElButton
          text
          circle
          ref="historySearchButton"
          class="sidebar-search-button"
          :icon="Search"
          aria-label="搜索对话"
          aria-controls="policy-history-search"
          :aria-expanded="historySearchOpen"
          title="搜索对话"
          @click="toggleHistorySearch"
        />
      </div>
      <ElButton class="new-chat" :icon="ChatDotRound" @click="handleNewChat">新建对话</ElButton>
      <nav class="feature-nav" aria-label="个人功能">
        <button type="button" :disabled="connectionStatus === 'connecting'" @click="openWriting">
          <ElIcon aria-hidden="true"><EditPen /></ElIcon>
          公文写作
        </button>
        <button type="button" :class="{ active: isFavoritesRoute }" @click="openFavorites">
          <ElIcon aria-hidden="true"><Star /></ElIcon>
          收藏夹
          <span v-if="authUser && favorites.length" class="favorite-count">{{ favorites.length }}</span>
        </button>
        <button type="button" :class="{ active: isKnowledgeRoute }" @click="router.push('/kbs')">
          <ElIcon aria-hidden="true"><FolderOpened /></ElIcon>
          知识库
        </button>
      </nav>
      <div id="policy-history-search" v-show="historySearchOpen" class="history-search">
        <ElInput
          ref="historySearchInput"
          v-model="historyQuery"
          :prefix-icon="Search"
          type="search"
          :placeholder="authUser ? '搜索历史对话' : '搜索临时对话'"
          :aria-label="authUser ? '搜索历史对话' : '搜索临时对话'"
          @keydown.esc.stop.prevent="closeHistorySearch(true)"
        />
      </div>
      <div class="history-heading">对话历史</div>
      <ElButton
        v-if="!authUser"
        class="history-login"
        round
        @click="requireLogin('账号登录')"
      >登录同步历史对话</ElButton>
      <nav
        class="history-list"
        :aria-label="authUser ? '历史对话' : '临时对话'"
      >
        <div
          v-for="session in visibleSessions"
          :key="session.id"
          class="history-row"
          :class="{ active: session.id === chatId }"
        >
          <button
            class="history-item"
            :aria-current="session.id === chatId ? 'page' : undefined"
            :title="session.title"
            @click="selectSession(session)"
          >
            <span>{{ session.title }}</span>
          </button>
          <button
            type="button"
            class="history-more"
            :class="{ open: historyMenuOpen && historyMenuSessionId === session.id }"
            aria-label="对话操作"
            title="更多操作"
            @click.stop="toggleHistoryMenu(session, $event)"
          >
            ⋯
          </button>
          <div
            v-if="historyMenuOpen && historyMenuSessionId === session.id"
            class="history-menu"
            role="menu"
            aria-label="对话操作"
            :style="historyMenuStyle"
            @click.stop
          >
            <button type="button" role="menuitem" @click="favoriteSession(session)">收藏</button>
            <button type="button" role="menuitem" @click="openRenameSession(session)">重命名</button>
            <button type="button" role="menuitem" class="danger" @click="deleteSessionFromMenu(session)">删除</button>
          </div>
        </div>
        <p v-if="!visibleSessions.length && (historyQuery.trim() || authUser)" class="history-empty">
          {{ historyQuery.trim() ? '没有匹配的对话' : '还没有历史对话' }}
        </p>
      </nav>
      <footer class="sidebar-footer">
        <div ref="accountAreaRef" class="account-area">
          <Transition name="chat-pop">
            <div
              v-if="accountMenuOpen && authUser"
              class="account-menu"
              role="menu"
              aria-label="账号菜单"
            >
              <button type="button" role="menuitem" @click="openProfileFromMenu">
                <ElIcon aria-hidden="true"><User /></ElIcon> 个人中心
              </button>
              <button type="button" role="menuitem" @click="openFavoritesFromMenu">
                <ElIcon aria-hidden="true"><Star /></ElIcon> 我的收藏
              </button>
              <button
                v-if="authUser.role === 'ADMIN'"
                type="button"
                role="menuitem"
                @click="openAdmin"
              >
                <ElIcon aria-hidden="true"><Setting /></ElIcon> 管理后台
              </button>
              <RouterLink to="/docs" role="menuitem">
                <ElIcon aria-hidden="true"><QuestionFilled /></ElIcon> 使用说明
              </RouterLink>
              <div class="account-menu-divider"></div>
              <button
                type="button"
                role="menuitem"
                class="danger"
                @click="openLogoutConfirm"
              >
                <ElIcon aria-hidden="true"><SwitchButton /></ElIcon> 退出登录
              </button>
            </div>
          </Transition>
          <button
            v-if="authUser"
            type="button"
            class="account-card"
            aria-haspopup="menu"
            :aria-expanded="accountMenuOpen"
            @click.stop="accountMenuOpen = !accountMenuOpen"
          >
            <img
              class="account-avatar"
              :src="avatarSrc(authUser)"
              alt=""
              @error="onAvatarError"
            />
            <span class="account-name-label">{{ displayNameOf(authUser) }}</span>
            <ElIcon class="account-chevron" aria-hidden="true">
              <component :is="accountMenuOpen ? ArrowDown : ArrowUp" />
            </ElIcon>
          </button>
          <button
            v-else
            type="button"
            class="account-card guest"
            @click="requireLogin('账号登录')"
          >
            <span class="account-avatar guest-avatar" aria-hidden="true">
              <ElIcon><UserFilled /></ElIcon>
            </span>
            <span class="account-name-label">请登录</span>
          </button>
          <RouterLink
            v-if="!authUser"
            class="sidebar-help"
            to="/docs"
            aria-label="使用说明"
            title="使用说明"
          ><ElIcon aria-hidden="true"><QuestionFilled /></ElIcon></RouterLink>
        </div>
      </footer>
    </aside>
    </div>
    <div
      v-if="!sidebarCollapsed"
      class="sidebar-resizer"
      :class="{ dragging: sidebarResizing }"
      role="separator"
      aria-orientation="vertical"
      aria-label="调整侧边栏宽度"
      :aria-valuenow="sidebarWidth || 238"
      aria-valuemin="200"
      aria-valuemax="360"
      tabindex="0"
      title="拖动调整侧边栏宽度，双击恢复默认"
      @pointerdown.prevent="startSidebarResize"
      @dblclick="resetSidebarWidth"
      @keydown.left.prevent="nudgeSidebarWidth(-12)"
      @keydown.right.prevent="nudgeSidebarWidth(12)"
    ></div>
    <main v-if="isKnowledgeRoute" class="shell-content-main">
      <router-view />
    </main>
    <main v-else class="chat-workspace" :class="{ 'welcome-mode': !hasConversation }">
      <header class="workspace-header">
        <div class="header-left">
          <button
            type="button"
            class="mobile-menu"
            :aria-label="sidebarOpen ? '关闭会话导航' : '打开会话导航'"
            aria-controls="policy-chat-sidebar"
            :aria-expanded="sidebarOpen"
            @click="sidebarOpen = !sidebarOpen"
          >
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" aria-hidden="true">
              <path d="M4 6h16M4 12h16M4 18h16" />
            </svg>
          </button>
          <button
            type="button"
            class="toggle-sidebar"
            :aria-label="sidebarCollapsed ? '展开侧边栏' : '收起侧边栏'"
            aria-controls="policy-chat-sidebar"
            :aria-expanded="!sidebarCollapsed"
            @click="sidebarCollapsed = !sidebarCollapsed"
          >
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true">
              <rect x="3.5" y="4.5" width="17" height="15" rx="2" /><path d="M9 5v14" />
            </svg>
          </button>
          <div v-if="hasConversation" class="header-title">
            <span class="session-title">{{ currentSession?.title || '政策对话' }}</span>
          </div>
        </div>
        <div class="header-actions">
          <RouterLink class="home-link" to="/docs">使用说明</RouterLink>
        </div>
      </header>
      <div class="workspace-body">
        <section v-if="!hasConversation" class="welcome chat-content-enter" aria-labelledby="welcome-title">
          <h1 id="welcome-title">
            <span :key="selectedMode === 'writing'" class="chat-content-enter">
              {{ selectedMode === 'writing' ? '今天想起草什么公文？' : '今天想了解什么政策？' }}
            </span>
          </h1>
        </section>
      <div
        v-if="hasConversation"
        ref="scrollContainer"
        class="conversation-scroll"
        @scroll="handleScroll"
      >
        <div
          class="messages-inner chat-content-enter"
          aria-label="对话消息"
          aria-live="polite"
          aria-relevant="additions"
        >
          <div v-if="selectionMode" class="selection-hint-wrap">
            <button
              type="button"
              class="selection-hint-btn"
              @click="selectAllMessages"
            >
              {{ allSelectableSelected ? '已全选以下消息' : '点击全选以下消息' }}
            </button>
          </div>
          <article
            v-for="(msg, index) in messages"
            :key="index"
            class="message-row"
            :class="[
              msg.isUser ? 'row-user' : 'row-assistant',
              { selecting: selectionMode, selected: selectionMode && isMessageSelected(msg) }
            ]"
          >
            <button
              v-if="selectionMode"
              type="button"
              class="msg-check"
              role="checkbox"
              :aria-checked="isMessageSelected(msg)"
              :aria-label="
                msg.isUser ? '选择用户消息' : '选择助手回答'
              "
              :disabled="!isSelectableMessage(msg)"
              @click="toggleMessageSelection(msg)"
            >
              <span aria-hidden="true">{{ isMessageSelected(msg) ? '✓' : '' }}</span>
            </button>
            <template v-if="msg.isUser"
              ><div class="user-bubble">{{ msg.content }}</div></template
            >
            <template v-else>
              <ResearchProgress
                v-if="msg.researchSteps?.length || msg.steps?.length"
                :mode="msg.mode"
                :steps="msg.researchSteps || []"
                :agent-steps="msg.steps || []"
                :finished="msg.finished"
                :stopped="msg.stopped"
                :failed="Boolean(msg.error)"
                :elapsed-seconds="msg.elapsedSeconds"
              />
              <p v-if="webSearchFailed(msg)" class="web-search-notice" role="status">
                公开搜索暂不可用，本次使用已取得的资料。
              </p>
              <div
                v-if="msg.content"
                class="markdown-body ai-bubble"
                v-mermaid="msg.finished"
                @click="openCitation($event, msg, index)"
                v-html="
                  renderAnswer(
                    msg.content,
                    msg.sources,
                    `answer-${index}`
                  )
                "
              ></div>
              <div
                v-else-if="msg.queue"
                class="queue-status"
                role="status"
                aria-live="polite"
              >
                <span class="queue-dot" aria-hidden="true"></span>
                {{
                  msg.queue.ahead > 0
                    ? `前方还有 ${msg.queue.ahead} 个请求，轮到后自动生成`
                    : '你排在第 1 位，正在等待空闲名额'
                }}
              </div>
              <div
                v-else-if="
                  !msg.researchSteps?.length &&
                  connectionStatus === 'connecting' &&
                  index === messages.length - 1
                "
                class="loading-answer"
                role="status"
                :aria-label="msg.mode === 'research' ? '正在查找政策依据' : '正在生成回答'"
              >
                <template v-if="msg.mode === 'research'">
                  <span class="loading-dot"></span>正在查找政策依据…
                </template>
                <span v-else class="typing-dots" aria-hidden="true">
                  <span></span><span></span><span></span>
                </span>
              </div>
              <p v-if="msg.error" class="message-error" role="alert">
                {{ msg.error }}
              </p>
              <p v-if="msg.stopped" class="message-status">
                已停止生成，已收到的内容已保留。
              </p>
              <div v-if="!selectionMode" class="answer-actions">
                <button
                  v-if="answerSources(msg).length"
                  class="sources-toggle"
                  @click="showSources(msg, index)"
                >
                  <span aria-hidden="true">▤</span>
                  {{ answerSources(msg).length }} 条引用原文
                  <span aria-hidden="true">↗</span>
                </button>
                <button
                  v-if="
                    msg.content &&
                    !(
                      connectionStatus === 'connecting' &&
                      index === messages.length - 1
                    )
                  "
                  class="copy-answer"
                  @click="copyMessage(msg, index)"
                >
                  {{
                    copiedIndex === index ? '已复制' : '复制回答'
                  }}</button><button
                  v-if="msg.content"
                  class="copy-answer"
                  @click="enterSelectionMode(msg)"
                >
                  ☆ 收藏</button
                ><button
                  v-if="msg.content"
                  class="copy-answer"
                  @click="openFeedback(msg, index)"
                >
                  {{
                    feedbackFor(msg)
                      ? feedbackFor(msg).rating === 1
                        ? '已反馈 · 有用'
                        : '已反馈 · 无用'
                      : '反馈'
                  }}
                </button>
              </div>
              <div
                v-if="feedbackOpenIndex === index && msg.content"
                class="feedback-panel chat-content-enter"
              >
                <div class="feedback-choices">
                  <button
                    type="button"
                    class="feedback-choice"
                    :class="{ active: feedbackForm.rating === 1 }"
                    @click="feedbackForm.rating = 1"
                  >
                    👍 有用
                  </button>
                  <button
                    type="button"
                    class="feedback-choice"
                    :class="{ active: feedbackForm.rating === -1 }"
                    @click="feedbackForm.rating = -1"
                  >
                    👎 无用
                  </button>
                </div>
                <input
                  v-model.trim="feedbackForm.comment"
                  class="feedback-input"
                  maxlength="500"
                  placeholder="可选：补充说明（最多 500 字）"
                  aria-label="反馈说明"
                />
                <div class="feedback-actions">
                  <button
                    type="button"
                    class="feedback-submit"
                    :disabled="feedbackSubmitting || !feedbackForm.rating"
                    @click="submitFeedbackForm(msg)"
                  >
                    {{ feedbackSubmitting ? '提交中…' : '提交反馈' }}
                  </button>
                  <button
                    type="button"
                    class="feedback-cancel"
                    @click="closeFeedback"
                  >
                    取消
                  </button>
                </div>
              </div>
            </template>
          </article>
          <div ref="messagesEnd"></div>
        </div>
      </div>
      <button
        v-if="showScrollDown"
        class="scroll-down"
        aria-label="回到最新消息"
        @click="scrollToBottom"
      >
        ↓
      </button>
      <div v-if="!selectionMode" class="composer-area">
        <div v-if="selectedMode !== 'writing'" ref="scopeAreaRef" class="composer-scope">
          <span class="scope-label">检索范围</span>
          <span v-if="kbScopeNeedsConfirm" class="scope-pending">待确认新范围</span>
          <template v-if="kbScopeIds.length">
            <span
              v-for="id in kbScopeIds"
              :key="id"
              class="scope-pill"
              :class="{ invalid: invalidScopeIds.includes(id) }"
              :title="kbScopeName(id)"
            >
              <span class="scope-pill-name">{{ kbScopeName(id) }}</span>
              <button
                type="button"
                class="scope-pill-x"
                :aria-label="`移出 ${kbScopeName(id)}`"
                @click="removeKbScope(id)"
              >×</button>
            </span>
          </template>
          <span v-else-if="!kbScopeNeedsConfirm" class="scope-default">未选择 · 默认公开政策库</span>
          <button
            type="button"
            class="scope-adjust"
            aria-haspopup="dialog"
            :aria-expanded="scopePickerOpen"
            @click="toggleScopePicker"
          >调整范围</button>
          <div v-if="scopePickerOpen" class="scope-popover" role="dialog" aria-label="选择检索范围">
            <div class="scope-popover-head">
              <strong>检索范围</strong>
              <button type="button" class="scope-link" @click="scopePickerOpen = false">完成</button>
            </div>
            <p class="scope-popover-hint">不选时默认检索公开政策库；一次最多选择 10 个知识库。</p>
            <div v-if="kbCatalogLoading" class="scope-empty">加载知识库列表…</div>
            <div v-else-if="!kbCatalog.length" class="scope-empty">
              {{ kbCatalogError || '暂无可访问的知识库' }}
              <button type="button" class="scope-link" @click="refreshKbCatalog()">重试</button>
            </div>
            <div v-else class="scope-popover-list">
              <template v-if="scopeCatalogGroups.publicKbs.length">
                <div class="scope-group-label">公开知识库</div>
                <button
                  v-for="kb in scopeCatalogGroups.publicKbs"
                  :key="kb.id"
                  type="button"
                  class="scope-option"
                  :class="{ on: kbScopeIds.includes(kb.id) }"
                  :aria-pressed="kbScopeIds.includes(kb.id)"
                  @click="toggleKbScopeOption(kb.id)"
                >
                  <span class="scope-option-name">{{ kb.name }}</span>
                  <span class="scope-option-mark">{{ kbScopeIds.includes(kb.id) ? '✓' : '' }}</span>
                </button>
              </template>
              <template v-if="scopeCatalogGroups.privateKbs.length">
                <div class="scope-group-label">可访问的私有库</div>
                <button
                  v-for="kb in scopeCatalogGroups.privateKbs"
                  :key="kb.id"
                  type="button"
                  class="scope-option"
                  :class="{ on: kbScopeIds.includes(kb.id) }"
                  :aria-pressed="kbScopeIds.includes(kb.id)"
                  @click="toggleKbScopeOption(kb.id)"
                >
                  <span class="scope-option-name">{{ kb.name }}</span>
                  <span class="scope-option-role">{{ scopeRoleLabel(kb.role) }}</span>
                  <span class="scope-option-mark">{{ kbScopeIds.includes(kb.id) ? '✓' : '' }}</span>
                </button>
              </template>
            </div>
            <div class="scope-popover-foot">
              <button v-if="kbScopeNeedsConfirm" type="button" class="scope-link scope-confirm-btn" @click="confirmCurrentScope">
                {{ kbScopeIds.length ? '确认当前范围' : '确认使用公开政策库' }}
              </button>
              <button type="button" class="scope-link" @click="resetScopeToDefault">重置为公开政策库</button>
            </div>
          </div>
        </div>
        <div v-if="(scopeError || kbScopeNeedsConfirm) && selectedMode !== 'writing'" class="scope-alert" role="alert">
          <span>{{ scopeError || '之前选择的知识库已失效，请确认新的检索范围后再提问。' }}</span>
          <button v-if="kbScopeNeedsConfirm" type="button" class="scope-link scope-confirm-btn" @click="confirmCurrentScope">
            {{ kbScopeIds.length ? '确认当前范围' : '确认使用公开政策库' }}
          </button>
          <button type="button" class="scope-link" @click="openScopePicker">重新选择</button>
          <button v-if="!kbScopeNeedsConfirm || kbScopeIds.length" type="button" class="scope-link" @click="resetScopeToDefault">重置为公开政策库</button>
        </div>
        <Transition name="chat-expand">
          <div v-if="selectedMode === 'writing' && writingTypePanelOpen" class="writing-types-reveal">
            <div class="writing-types-clip">
              <div
                class="writing-types-panel"
                role="dialog"
                aria-label="选择写作类型"
              >
                <button
                  type="button"
                  class="writing-types-arrow left"
                  aria-label="向左查看更多写作类型"
                  :disabled="!writingScroll.left"
                  @click="scrollWritingTypes(-1)"
                >
                  ‹
                </button>
                <div
                  ref="writingTypesListRef"
                  class="writing-types-list"
                  @scroll="updateWritingScroll"
                >
                  <button
                    v-for="type in writingTypes"
                    :key="type.id"
                    type="button"
                    class="writing-type-card"
                    :class="{ active: writingType === type.id }"
                    :aria-pressed="writingType === type.id"
                    @click="pickWritingType(type)"
                  >
                    <span class="writing-type-head">
                      <span class="writing-type-icon" aria-hidden="true">{{
                        writingTypeIcon(type.id)
                      }}</span>
                      <strong>{{ type.label }}</strong>
                    </span>
                    <small>{{ type.description }}</small>
                  </button>
                </div>
                <button
                  type="button"
                  class="writing-types-arrow right"
                  aria-label="向右查看更多写作类型"
                  :disabled="!writingScroll.right"
                  @click="scrollWritingTypes(1)"
                >
                  ›
                </button>
              </div>
            </div>
          </div>
        </Transition>
        <form
          ref="composerRef"
          class="composer"
          :class="{ focused: isInputFocused }"
          @submit.prevent="sendMessage"
        >
          <textarea
            ref="textareaRef"
            v-model="inputMessage"
            :aria-label="selectedMode === 'writing' ? '公文写作要求' : '政策问题'"
            :placeholder="composerPlaceholder"
            maxlength="8000"
            rows="2"
            :disabled="connectionStatus === 'connecting'"
            @keydown="handleKeydown"
            @input="handleInput"
            @focus="isInputFocused = true"
            @blur="isInputFocused = false"
          ></textarea>
          <div class="composer-toolbar">
            <div class="mode-picker">
              <template v-if="selectedMode !== 'writing'">
                <button
                  type="button"
                  class="mode-trigger"
                  :aria-pressed="selectedMode === 'research'"
                  :disabled="connectionStatus === 'connecting'"
                  @click="toggleResearch"
                >
                  <ElIcon aria-hidden="true"><Aim /></ElIcon>
                  深度思考
                  <ElIcon v-if="selectedMode === 'research'" aria-hidden="true"><Check /></ElIcon>
                </button>
                <button
                  type="button"
                  class="mode-trigger"
                  :aria-pressed="webSearchEnabled"
                  :disabled="connectionStatus === 'connecting'"
                  @click="webSearchEnabled = !webSearchEnabled"
                >
                  <ElIcon aria-hidden="true"><Search /></ElIcon>
                  联网搜索
                  <ElIcon v-if="webSearchEnabled" aria-hidden="true"><Check /></ElIcon>
                </button>
              </template>
              <div v-if="selectedMode === 'writing'" class="writing-chip">
                <button
                  type="button"
                  class="writing-chip-label"
                  aria-label="选择写作类型"
                  @click="toggleWritingTypePanel"
                >
                  <ElIcon aria-hidden="true"><EditPen /></ElIcon> 写作
                  <span v-if="writingTypeLabel" class="writing-chip-type"
                    >· {{ writingTypeLabel }}</span
                  >
                </button>
                <button
                  type="button"
                  class="writing-chip-close"
                  aria-label="退出写作模式"
                  @click="clearWriting"
                >
                  ×
                </button>
              </div>
            </div>
            <span v-if="!hasConversation && modeHint" class="mode-hint">{{
              modeHint
            }}</span
            ><span class="keyboard-hint">Enter 发送</span>
            <ElButton
              v-if="connectionStatus === 'connecting'"
              key="stop"
              circle
              type="primary"
              class="send-button stop-button"
              aria-label="停止生成"
              @click="stopGenerate"
            >
              <span class="stop-mark" aria-hidden="true"></span>
            </ElButton>
            <ElButton
              v-else
              key="send"
              circle
              type="primary"
              native-type="submit"
              :icon="Top"
              class="send-button"
              :aria-label="selectedMode === 'writing' ? '发送写作要求' : '发送问题'"
              :disabled="!inputMessage.trim()"
            />
          </div>
        </form>
        <div v-if="hasConversation" class="composer-meta">
          <ElButton
            v-if="connectionStatus !== 'connecting'"
            link
            :icon="RefreshRight"
            class="regenerate"
            @click="regenerate"
          >重新生成</ElButton><span>{{
              authUser
                ? '对话自动保存到账号历史 · 点击引用查看官方原文'
                : '临时对话 · 刷新后清空 · 点击引用查看官方原文'
            }}</span>
        </div>
      </div>
      <section v-if="!hasConversation" :key="selectedMode === 'writing'" class="welcome-suggestions chat-content-enter" aria-labelledby="welcome-examples">
        <h2 id="welcome-examples">{{ selectedMode === 'writing' ? '写作示例' : '试着问问' }}</h2>
        <button
          v-for="suggestion in currentSuggestions"
          :key="suggestion"
          type="button"
          class="prompt-pill"
          @click="askSuggestion(suggestion)"
        >
          <span>{{ suggestion }}</span>
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M5 12h14m-5-5 5 5-5 5" />
          </svg>
        </button>
      </section>
      <div v-if="selectionMode" class="selection-bar">
        <label class="selection-all">
          <input
            type="checkbox"
            :checked="allSelectableSelected"
            :disabled="!selectableMessages.length"
            @change="toggleSelectAll"
          />
          <span>全选</span>
        </label>
        <div class="selection-center">
          <button
            type="button"
            class="selection-save"
            :disabled="!selectedCount"
            @click="openSaveFavoriteDialog"
          >
            <svg
              width="20"
              height="20"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2"
              aria-hidden="true"
            >
              <path d="M6 3h12a1 1 0 0 1 1 1v17l-7-4-7 4V4a1 1 0 0 1 1-1z" />
            </svg>
            <span>{{ selectedCount ? `收藏（${selectedCount}）` : '收藏' }}</span>
          </button>
        </div>
        <button
          type="button"
          class="selection-close"
          aria-label="退出选择"
          @click="exitSelectionMode"
        >
          ×
        </button>
      </div>
      </div>
      <p v-if="!hasConversation" class="welcome-footer">AI 生成内容仅供参考，办理请以官方规定为准。</p>
      <Transition name="chat-screen">
        <div v-if="favoritesView" class="favorites-page">
          <template v-if="favoritesView === 'list'">
            <header class="favorites-page-header">
              <h1>我的收藏</h1>
              <div class="favorites-toolbar">
                <div class="favorites-tabs" role="tablist" aria-label="收藏筛选">
                  <button
                    v-for="tab in favoriteTabs"
                    :key="tab.value"
                    type="button"
                    role="tab"
                    :aria-selected="favoritesFilter === tab.value"
                    :class="{ active: favoritesFilter === tab.value }"
                    @click="favoritesFilter = tab.value"
                  >
                    {{ tab.label }}
                  </button>
                </div>
                <button
                  type="button"
                  class="favorites-manage-btn"
                  @click="toggleFavoritesManage"
                >
                  {{ favoritesManageMode ? '完成' : '批量管理' }}
                </button>
              </div>
            </header>
            <div class="favorites-page-content">
              <p v-if="favoritesLoading" class="favorites-empty">加载中…</p>
              <p v-else-if="!filteredFavorites.length" class="favorites-empty">
                {{
                  favorites.length
                    ? '该分类下还没有收藏'
                    : '还没有收藏。在对话中点击“☆ 收藏”选择消息，保存到收藏夹。'
                }}
              </p>
              <div v-else class="favorites-grid">
                <article
                  v-for="fav in filteredFavorites"
                  :key="fav.id"
                  class="favorite-card"
                  :class="{
                    selected:
                      favoritesManageMode && batchSelectedIds.includes(fav.id)
                  }"
                  @click="onFavoriteCardClick(fav)"
                >
                  <button
                    v-if="favoritesManageMode"
                    type="button"
                    class="favorite-card-check"
                    role="checkbox"
                    :aria-checked="batchSelectedIds.includes(fav.id)"
                    :aria-label="`选择收藏 ${fav.title}`"
                    @click.stop="toggleBatchFavorite(fav.id)"
                  >
                    <span aria-hidden="true">{{
                      batchSelectedIds.includes(fav.id) ? '✓' : ''
                    }}</span>
                  </button>
                  <h3 class="favorite-card-title">{{ fav.title }}</h3>
                  <p class="favorite-card-preview">
                    {{ fav.preview || '（无预览内容）' }}
                  </p>
                  <div class="favorite-card-meta">
                    <span>{{ formatTime(fav.createdAt) }}</span>
                    <span
                      >{{ favoriteModeLabel(fav.mode) }} ·
                      {{ fav.messageCount }} 条消息</span
                    >
                  </div>
                </article>
              </div>
            </div>
            <footer v-if="favoritesManageMode" class="favorites-manage-bar">
              <label class="selection-all">
                <input
                  type="checkbox"
                  :checked="allFilteredSelected"
                  :disabled="!filteredFavorites.length"
                  @change="toggleSelectAllFavorites"
                />
                <span>全选（{{ batchSelectedIds.length }}）</span>
              </label>
              <button
                type="button"
                class="favorites-delete-selected"
                :disabled="!batchSelectedIds.length"
                @click="deleteSelectedFavorites"
              >
                删除选中
              </button>
            </footer>
          </template>
          <template v-else-if="favoritesView === 'detail'">
            <div class="favorite-detail-top">
              <button
                type="button"
                class="favorite-back"
                aria-label="返回收藏列表"
                @click="backToFavorites"
              >
                ←
              </button>
              <div v-if="activeFavorite" class="favorite-detail-actions">
                <button
                  type="button"
                  class="favorite-action-btn"
                  :disabled="!favoriteConversationExists(activeFavorite)"
                  :title="
                    favoriteConversationExists(activeFavorite)
                      ? '回到原会话继续提问'
                      : '原对话已删除'
                  "
                  @click="continueFromFavorite(activeFavorite)"
                >
                  继续对话
                </button>
                <button
                  type="button"
                  class="favorite-action-btn danger"
                  @click="deleteActiveFavorite"
                >
                  取消收藏
                </button>
              </div>
            </div>
            <div v-if="favoriteDetailLoading" class="favorites-empty">加载中…</div>
            <div v-else-if="activeFavorite" class="favorite-detail-body">
              <div class="favorite-detail-heading">
                <div class="favorite-detail-title-row">
                  <h1>{{ activeFavorite.summary.title }}</h1>
                  <button
                    type="button"
                    class="favorite-rename-btn"
                    @click="startRenameFavorite"
                  >
                    改标题
                  </button>
                </div>
                <div v-if="renamingFavorite" class="favorite-rename-row">
                  <input
                    v-model.trim="favoriteRenameTitle"
                    maxlength="100"
                    placeholder="收藏标题"
                    @keydown.enter.prevent="saveFavoriteRename"
                  />
                  <button
                    type="button"
                    class="favorite-rename-save"
                    :disabled="!favoriteRenameTitle"
                    @click="saveFavoriteRename"
                  >
                    保存
                  </button>
                  <button
                    type="button"
                    class="favorite-rename-cancel"
                    @click="renamingFavorite = false"
                  >
                    取消
                  </button>
                </div>
                <p class="favorite-detail-date">
                  {{ formatDate(activeFavorite.summary.createdAt) }} ｜
                  内容由 AI 生成，仅供参考
                </p>
                <p
                  v-if="favoriteConversationDeleted"
                  class="favorite-detail-notice"
                >
                  原对话已删除，无法继续对话
                </p>
                <p
                  v-if="favoriteDetailNotice"
                  class="favorite-detail-notice"
                  role="alert"
                >
                  {{ favoriteDetailNotice }}
                </p>
              </div>
              <div class="favorite-detail-messages">
                <article
                  v-for="(message, index) in activeFavorite.messages"
                  :key="message.id"
                  class="message-row"
                  :class="
                    message.role === 'USER' ? 'row-user' : 'row-assistant'
                  "
                >
                  <template v-if="message.role === 'USER'"
                    ><div class="user-bubble">{{ message.content }}</div></template
                  >
                  <template v-else>
                    <div
                      class="markdown-body ai-bubble"
                      v-mermaid="true"
                      @click="openFavoriteCitation($event, message, index)"
                      v-html="
                        renderAnswer(
                          message.content,
                          message.sources,
                          `favorite-${activeFavorite.id}`
                        )
                      "
                    ></div>
                  </template>
                </article>
              </div>
            </div>
          </template>
        </div>
      </Transition>
      <Transition name="chat-screen">
        <div v-if="profileView" class="favorites-page profile-page">
          <div class="favorite-detail-top">
            <button
              type="button"
              class="favorite-back"
              aria-label="返回对话"
              @click="closeProfile"
            >
              ←
            </button>
          </div>
          <div class="profile-content">
            <h1 class="profile-title">个人资料</h1>
            <div class="profile-avatar-wrap">
              <img
                class="profile-avatar"
                :src="avatarSrc(authUser)"
                alt="头像"
                @error="onAvatarError"
              />
              <button
                type="button"
                class="profile-avatar-btn"
                :disabled="avatarUploading"
                @click="triggerAvatarUpload"
              >
                {{ avatarUploading ? '上传中…' : '更换头像' }}
              </button>
              <input
                ref="avatarInputRef"
                type="file"
                accept="image/jpeg,image/png,image/webp"
                class="profile-file-input"
                @change="onAvatarSelected"
              />
              <p class="profile-avatar-hint">支持 JPG / PNG / WebP，不超过 2MB</p>
            </div>
            <div class="profile-form">
              <label class="profile-row profile-row-edit">
                <span class="profile-label">名称</span>
                <input
                  v-model.trim="profileForm.displayName"
                  class="profile-input"
                  maxlength="20"
                  placeholder="输入显示名称"
                  aria-label="名称"
                />
                <ElIcon class="profile-row-icon" aria-hidden="true"><EditPen /></ElIcon>
              </label>
              <div class="profile-row">
                <span class="profile-label">角色</span>
                <span
                  class="profile-role"
                  :class="{ admin: authUser?.role === 'ADMIN' }"
                >
                  <span class="profile-role-dot" aria-hidden="true"></span>
                  {{ roleLabel(authUser?.role) }}
                </span>
                <span class="profile-role-note">
                  {{ authUser?.role === 'ADMIN' ? '可进入管理后台' : '普通账号权限' }}
                </span>
              </div>
              <div
                ref="genderSelectRef"
                class="profile-row profile-row-select"
                :class="{ open: genderMenuOpen }"
              >
                <span class="profile-label">性别</span>
                <button
                  ref="genderTriggerRef"
                  type="button"
                  class="profile-select-trigger"
                  role="combobox"
                  aria-haspopup="listbox"
                  aria-controls="profile-gender-listbox"
                  :aria-expanded="genderMenuOpen"
                  aria-label="性别"
                  @click="toggleGenderMenu"
                  @keydown.down.prevent="openGenderMenu"
                  @keydown.up.prevent="openGenderMenu"
                  @keydown.esc.stop.prevent="closeGenderMenu(true)"
                >
                  <span>{{ genderLabel(profileForm.gender) }}</span>
                  <ElIcon
                    class="profile-select-caret"
                    :class="{ open: genderMenuOpen }"
                    aria-hidden="true"
                  ><ArrowDown /></ElIcon>
                </button>
                <Transition name="chat-pop">
                  <ul
                    v-if="genderMenuOpen"
                    id="profile-gender-listbox"
                    ref="genderMenuRef"
                    class="profile-select-menu"
                    role="listbox"
                    aria-label="性别选项"
                    tabindex="-1"
                    @keydown.down.prevent="moveGender(1)"
                    @keydown.up.prevent="moveGender(-1)"
                    @keydown.enter.prevent="pickGender(activeGenderIndex)"
                    @keydown.esc.stop.prevent="closeGenderMenu(true)"
                  >
                    <li
                      v-for="(option, index) in genderOptions"
                      :key="option.value"
                      role="option"
                      :aria-selected="profileForm.gender === option.value"
                      :class="{
                        selected: profileForm.gender === option.value,
                        active: activeGenderIndex === index
                      }"
                      @click="pickGender(index)"
                      @mouseenter="activeGenderIndex = index"
                    >
                      <span>{{ option.label }}</span>
                      <ElIcon
                        v-if="profileForm.gender === option.value"
                        aria-hidden="true"
                      ><Check /></ElIcon>
                    </li>
                  </ul>
                </Transition>
              </div>
              <p v-if="profileError" class="login-error" role="alert">
                {{ profileError }}
              </p>
              <p v-if="profileNotice" class="profile-notice">{{ profileNotice }}</p>
              <button
                type="button"
                class="profile-save"
                :disabled="profileSaving"
                @click="saveProfile"
              >
                {{ profileSaving ? '保存中…' : '保存修改' }}
              </button>
            </div>
          </div>
        </div>
      </Transition>
    </main>
    <Teleport to="body">
      <Transition name="chat-dialog">
        <div
          v-if="loginFeature"
          class="favorites-overlay auth-overlay"
          @click.self="closeLogin"
        >
          <section
            class="auth-dialog"
            role="dialog"
            aria-modal="true"
            aria-labelledby="policy-auth-title"
          >
            <aside class="auth-aside" aria-hidden="true">
              <div class="auth-aside-brand">
                <img src="/logo.svg" alt="" />
                <span>政策通</span>
              </div>
              <div class="auth-aside-copy">
                <h3>让政策查询<br />像聊天一样简单</h3>
                <p>基于政策知识库的智能问答，回答附带原文依据。</p>
              </div>
              <ul class="auth-aside-points">
                <li>
                  <ElIcon><ChatDotRound /></ElIcon>
                  <span>政策问答，逐条引用原文</span>
                </li>
                <li>
                  <ElIcon><Aim /></ElIcon>
                  <span>深度思考，拆解办理条件与材料</span>
                </li>
                <li>
                  <ElIcon><Star /></ElIcon>
                  <span>登录后同步对话历史与收藏</span>
                </li>
              </ul>
            </aside>
            <div class="auth-main">
              <button
                type="button"
                class="auth-close"
                aria-label="关闭"
                :disabled="loginSubmitting"
                @click="closeLogin"
              >
                <ElIcon aria-hidden="true"><Close /></ElIcon>
              </button>
              <template v-if="showLoginForm">
                <header class="auth-heading">
                  <span class="auth-eyebrow">{{ loginMode === 'register' ? '新用户注册' : '账号登录' }}</span>
                  <h2 id="policy-auth-title">
                    {{ loginMode === 'register' ? '创建你的政策通账号' : '欢迎回来' }}
                  </h2>
                  <p class="auth-description">
                    {{
                      loginMode === 'register'
                        ? '注册后即可同步对话历史与收藏，并使用深度思考。'
                        : '使用账号和密码登录，继续你的政策咨询。'
                    }}
                  </p>
                </header>
                <form class="auth-form" novalidate @submit.prevent="submitAuth">
                  <div class="auth-field">
                    <label class="auth-label" for="policy-auth-username">用户名</label>
                    <div class="auth-input-wrap">
                      <ElIcon class="auth-input-icon" aria-hidden="true"><User /></ElIcon>
                      <input
                        id="policy-auth-username"
                        ref="loginUsernameInput"
                        v-model="loginForm.username"
                        class="auth-input"
                        name="username"
                        autocomplete="username"
                        maxlength="32"
                        :placeholder="loginMode === 'register' ? '3–32 位字母、数字或下划线' : '请输入用户名'"
                        :disabled="loginSubmitting"
                        required
                      />
                    </div>
                  </div>
                  <div class="auth-field">
                    <label class="auth-label" for="policy-auth-password">密码</label>
                    <div class="auth-input-wrap">
                      <ElIcon class="auth-input-icon" aria-hidden="true"><Lock /></ElIcon>
                      <input
                        id="policy-auth-password"
                        v-model="loginForm.password"
                        class="auth-input auth-input-password"
                        name="password"
                        :type="showPassword ? 'text' : 'password'"
                        :autocomplete="loginMode === 'register' ? 'new-password' : 'current-password'"
                        maxlength="128"
                        :placeholder="loginMode === 'register' ? '6–128 位密码' : '请输入密码'"
                        :disabled="loginSubmitting"
                        required
                      />
                      <button
                        type="button"
                        class="auth-eye"
                        :aria-label="showPassword ? '隐藏密码' : '显示密码'"
                        tabindex="-1"
                        @click="showPassword = !showPassword"
                      >
                        <ElIcon aria-hidden="true"><component :is="showPassword ? Hide : View" /></ElIcon>
                      </button>
                    </div>
                  </div>
                  <p v-if="loginError" class="auth-error" role="alert">{{ loginError }}</p>
                  <button type="submit" class="auth-submit" :disabled="loginSubmitting">
                    {{
                      loginSubmitting
                        ? loginMode === 'register' ? '注册中…' : '登录中…'
                        : loginMode === 'register' ? '注册并登录' : '登录'
                    }}
                  </button>
                </form>
                <div class="auth-actions">
                  <span class="auth-switch-label">{{ loginMode === 'register' ? '已有账号？' : '还没有账号？' }}</span>
                  <button
                    type="button"
                    class="auth-switch"
                    :disabled="loginSubmitting"
                    @click="toggleLoginMode"
                  >
                    {{ loginMode === 'register' ? '去登录' : '立即注册' }}
                  </button>
                </div>
                <div class="auth-divider"><span>或</span></div>
                <button
                  type="button"
                  class="auth-guest"
                  :disabled="loginSubmitting"
                  @click="closeLogin"
                >
                  以游客身份继续
                </button>
              </template>
              <template v-else>
                <header class="auth-heading">
                  <span class="auth-eyebrow">功能说明</span>
                  <h2 id="policy-auth-title">{{ loginTitle }}</h2>
                  <p class="auth-description">
                    该功能正在建设中。当前登录账号：{{ authUser?.username }}。
                  </p>
                </header>
                <button type="button" class="auth-submit" @click="closeLogin">知道了</button>
              </template>
            </div>
          </section>
        </div>
      </Transition>
    </Teleport>
    <Teleport to="body">
      <Transition name="chat-dialog">
        <div
          v-if="logoutConfirmOpen"
          class="favorites-overlay"
          @click.self="closeLogoutConfirm"
        >
          <section
            class="confirm-dialog"
            role="alertdialog"
            aria-modal="true"
            aria-labelledby="logout-confirm-title"
            aria-describedby="logout-confirm-desc"
          >
            <button
              type="button"
              class="favorites-close confirm-dialog-close"
              aria-label="关闭"
              @click="closeLogoutConfirm"
            >
              ×
            </button>
            <h2 id="logout-confirm-title">提示</h2>
            <p id="logout-confirm-desc">您是否要退出登录？</p>
            <div class="confirm-dialog-actions">
              <button
                type="button"
                class="dialog-secondary"
                @click="closeLogoutConfirm"
              >
                取消
              </button>
              <button
                type="button"
                class="dialog-primary"
                @click="confirmLogout"
              >
                确定
              </button>
            </div>
          </section>
        </div>
      </Transition>
    </Teleport>
    <Teleport to="body">
      <Transition name="chat-dialog">
        <div
          v-if="saveFavoriteDialogOpen"
          class="favorites-overlay"
          @click.self="saveFavoriteDialogOpen = false"
        >
          <section
            class="favorite-save-dialog"
            role="dialog"
            aria-modal="true"
            aria-labelledby="favorite-save-title"
          >
            <button
              type="button"
              class="favorites-close favorite-save-close"
              aria-label="关闭"
              @click="saveFavoriteDialogOpen = false"
            >
              ×
            </button>
            <h2 id="favorite-save-title">保存到收藏夹</h2>
            <p>已选择 {{ selectedCount }} 条消息</p>
            <label class="login-field"
              ><span>收藏标题</span
              ><input
                ref="favoriteTitleInput"
                v-model.trim="favoriteTitle"
                maxlength="100"
                placeholder="给这份收藏起个标题"
                @keydown.enter.prevent="confirmSaveFavorite"
            /></label>
            <p v-if="favoriteSaveError" class="login-error" role="alert">
              {{ favoriteSaveError }}
            </p>
            <div class="favorite-save-actions">
              <button
                type="button"
                class="dialog-secondary"
                @click="saveFavoriteDialogOpen = false"
              >
                取消
              </button>
              <button
                type="button"
                class="dialog-primary"
                :disabled="favoriteSaving"
                @click="confirmSaveFavorite"
              >
                {{ favoriteSaving ? '保存中…' : '保存收藏' }}
              </button>
            </div>
          </section>
        </div>
      </Transition>
      <Transition name="chat-dialog">
        <div
          v-if="renameDialogOpen"
          class="favorites-overlay"
          @click.self="closeRenameDialog"
        >
          <section
            class="favorite-save-dialog"
            role="dialog"
            aria-modal="true"
            aria-labelledby="rename-session-title"
          >
            <button
              type="button"
              class="favorites-close favorite-save-close"
              aria-label="关闭"
              @click="closeRenameDialog"
            >
              ×
            </button>
            <h2 id="rename-session-title">重命名对话</h2>
            <label class="login-field"
              ><span>对话标题</span
              ><input
                ref="renameTitleInput"
                v-model.trim="renameTitle"
                maxlength="100"
                placeholder="请输入对话标题"
                @keydown.enter.prevent="confirmRenameSession"
            /></label>
            <p v-if="renameError" class="login-error" role="alert">
              {{ renameError }}
            </p>
            <div class="favorite-save-actions">
              <button
                type="button"
                class="dialog-secondary"
                @click="closeRenameDialog"
              >
                取消
              </button>
              <button
                type="button"
                class="dialog-primary"
                :disabled="renameSaving"
                @click="confirmRenameSession"
              >
                {{ renameSaving ? '保存中…' : '保存' }}
              </button>
            </div>
          </section>
        </div>
      </Transition>
    </Teleport>
    <Transition name="chat-pop">
      <div v-if="favoriteToast" class="favorite-toast" role="status">
        {{ favoriteToast }}
      </div>
    </Transition>
    <EvidencePanel
      :sources="panelSources"
      :active-id="activeSource"
      :open="sourcesOpen"
      @close="sourcesOpen = false"
    />
    <UploadTaskPanel />
  </div>
</template>

<script setup>
import { computed, ref, onMounted, onBeforeUnmount, nextTick, watch } from 'vue'
import { useHead } from '@vueuse/head'
import { useRoute, useRouter } from 'vue-router'
import { ElButton, ElIcon, ElInput } from 'element-plus'
import { Aim, ArrowDown, ArrowUp, ChatDotRound, Check, Close, EditPen, FolderOpened, Hide, Lock, QuestionFilled, RefreshRight, Search, Setting, Star, SwitchButton, Top, User, UserFilled, View } from '@element-plus/icons-vue'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/icon/style/css'
import 'element-plus/es/components/input/style/css'
import {
  chatWithPolicyApp,
  chatWithResearchAgent,
  chatWithWriting,
  getCurrentUser,
  getWritingTypes,
  getConversations,
  getConversation,
  deleteConversation,
  renameConversation,
  getFavorites,
  getFavorite,
  createFavorite,
  renameFavorite,
  removeFavorite,
  batchDeleteFavorites,
  getFeedbacks,
  submitFeedback,
  apiUrl,
  getProfile,
  updateProfile,
  uploadAvatar,
  loginAccount,
  registerAccount,
  logoutAccount,
  listKnowledgeBases,
  getSelectedKbIds,
  setSelectedKbIds,
  isKbScopeConfirmationRequired,
  KB_SCOPE_CHANGE_EVENT
} from '../api'
import EvidencePanel from '../components/EvidencePanel.vue'
import ResearchProgress from '../components/ResearchProgress.vue'
import UploadTaskPanel from '../components/UploadTaskPanel.vue'
import { findInvalidKbIds, groupKnowledgeBases, MAX_SCOPE_KBS, normalizeKbIds } from '../utils/kbWorkbench.js'
import { resetUploadTasks, syncUploadTasksAccount } from '../stores/uploadTasks.js'
import { renderAnswer } from '../utils/markdown.js'
import { vMermaid } from '../directives/mermaid.js'
import { answerWithSources, citedSources } from '../utils/evidence.js'

useHead({
  title: '政策问答 - 政策通',
  meta: [
    {
      name: 'description',
      content:
        '基于政策知识库的智能问答助手，解答申请条件、办理材料和政策变化，回答附原文引用'
    },
    {
      name: 'keywords',
      content: '政策问答,政策解读,办事指南,政策助手,RAG知识库'
    }
  ]
})

const router = useRouter()
const route = useRoute()
const isKnowledgeRoute = computed(() => route.name === 'KnowledgeBases')
const isFavoritesRoute = computed(() => route.name === 'Favorites')
const selectedMode = ref('qa')
const webSearchEnabled = ref(false)
const fallbackWritingTypes = [
  { id: 'general', label: '通用公文', description: '自动判断文种并起草' },
  { id: 'notice', label: '通知', description: '发布事项、安排工作' },
  { id: 'request', label: '请示', description: '向上级请求指示或批准' },
  { id: 'report', label: '报告', description: '汇报工作、反映情况' },
  { id: 'letter', label: '函', description: '商洽、询问或答复事项' },
  { id: 'minutes', label: '会议纪要', description: '记录会议议定事项' },
  { id: 'speech', label: '讲话稿', description: '会议发言、致辞' }
]
const writingTypes = ref(fallbackWritingTypes)
const writingType = ref('')
const writingTypePanelOpen = ref(false)
const writingTypesListRef = ref(null)
const writingScroll = ref({ left: false, right: true })
const modeBeforeWriting = ref('qa')
const writingTypeLabel = computed(() => {
  const found = writingTypes.value.find((item) => item.id === writingType.value)
  return found?.label || ''
})
const writingTypeIcons = {
  general: '✎',
  notice: '▤',
  request: '↑',
  report: '▦',
  letter: '✉',
  minutes: '☰',
  speech: '◉'
}

function writingTypeIcon(id) {
  return writingTypeIcons[id] || '✎'
}

async function loadWritingTypes() {
  try {
    const data = await getWritingTypes()
    if (Array.isArray(data) && data.length) writingTypes.value = data
  } catch {
    /* 接口不可用时保留内置写作类型 */
  }
}
const modeHint = computed(() =>
  selectedMode.value === 'research'
    ? webSearchEnabled.value ? '多轮查证政策库与公开资料' : '多轮查证政策库'
    : selectedMode.value === 'writing'
      ? '按公文规范起草，事实仅来自你提供的素材'
      : ''
)
const composerPlaceholder = computed(() =>
  selectedMode.value === 'writing'
    ? writingTypeLabel.value
      ? `请输入公文主题和要点，将按「${writingTypeLabel.value}」规范起草…`
      : '请描述要写的公文主题、文种和要点，例如：请写一篇关于……的通知…'
    : selectedMode.value === 'research'
      ? '想深入分析什么政策问题？可按需查证知识库与公开官方资料…'
      : '想了解什么政策？可以直接问，也可以接着追问…'
)

// ── 检索范围（显式选择才携带 kbIds；未选择时由后端使用默认公开库） ──
const scopeAreaRef = ref(null)
const kbScopeIds = ref(getSelectedKbIds())
const kbCatalog = ref([])
const kbCatalogLoading = ref(false)
const kbCatalogLoaded = ref(false)
const kbCatalogError = ref('')
const invalidScopeIds = ref([])
const kbScopeNeedsConfirm = ref(isKbScopeConfirmationRequired())
const scopePickerOpen = ref(false)
const scopeError = ref('')
const scopeValidating = ref(false)
const scopeCatalogGroups = computed(() => groupKnowledgeBases(kbCatalog.value))

function scopeRoleLabel(role) {
  return { OWNER: '所有者', EDITOR: '编辑者', VIEWER: '只读', ADMIN: '管理员', USER: '普通用户' }[role] || role || '只读'
}

function kbScopeName(id) {
  if (invalidScopeIds.value.includes(id)) return '已失效的知识库'
  const found = kbCatalog.value.find((kb) => kb.id === id)
  return found?.name || `知识库 ${String(id).slice(0, 8)}`
}

async function refreshKbCatalog() {
  kbCatalogLoading.value = true
  kbCatalogError.value = ''
  try {
    const list = await listKnowledgeBases()
    kbCatalog.value = Array.isArray(list) ? list : []
    kbCatalogLoaded.value = true
    const invalid = findInvalidKbIds(kbScopeIds.value, kbCatalog.value)
    invalidScopeIds.value = invalid
    if (invalid.length) scopeError.value = '所选知识库已失效或无访问权限，请重新选择检索范围后再提问。'
    else if (kbScopeNeedsConfirm.value) scopeError.value = '之前选择的知识库已失效或无访问权限，已移出问答范围。请确认新的检索范围后再提问。'
    else scopeError.value = ''
    return kbCatalog.value
  } catch {
    kbCatalogError.value = '知识库范围加载失败，请重试'
    return null
  } finally {
    kbCatalogLoading.value = false
  }
}

function applyKbScope(ids) {
  const clean = setSelectedKbIds(normalizeKbIds(ids))
  kbScopeIds.value = clean
  kbScopeNeedsConfirm.value = false
  invalidScopeIds.value = []
  scopeError.value = ''
}

function handleScopeChangeEvent(event) {
  kbScopeIds.value = normalizeKbIds(Array.isArray(event?.detail) ? event.detail : getSelectedKbIds())
  kbScopeNeedsConfirm.value = isKbScopeConfirmationRequired()
  refreshKbCatalog()
}

function syncScopeFromStorage() {
  kbScopeIds.value = getSelectedKbIds()
  kbScopeNeedsConfirm.value = isKbScopeConfirmationRequired()
  invalidScopeIds.value = invalidScopeIds.value.filter((id) => kbScopeIds.value.includes(id))
  refreshKbCatalog()
}

// 用户确认新的检索范围（保留当前剩余范围，空范围即明确改用公开政策库）。
function confirmCurrentScope() {
  const clean = setSelectedKbIds(kbScopeIds.value)
  kbScopeIds.value = clean
  kbScopeNeedsConfirm.value = false
  invalidScopeIds.value = []
  scopeError.value = ''
  scopePickerOpen.value = false
  refreshKbCatalog()
}

function toggleScopePicker() {
  scopePickerOpen.value = !scopePickerOpen.value
  if (scopePickerOpen.value) refreshKbCatalog()
}

function openScopePicker() {
  scopePickerOpen.value = true
  refreshKbCatalog()
}

function toggleKbScopeOption(id) {
  if (kbScopeIds.value.includes(id)) {
    applyKbScope(kbScopeIds.value.filter((item) => item !== id))
    return
  }
  if (kbScopeIds.value.length >= MAX_SCOPE_KBS) {
    scopeError.value = '一次最多选择 10 个知识库'
    return
  }
  applyKbScope([...kbScopeIds.value, id])
}

function removeKbScope(id) {
  applyKbScope(kbScopeIds.value.filter((item) => item !== id))
}

function resetScopeToDefault() {
  applyKbScope([])
  scopePickerOpen.value = false
}

// 发送前确认显式检索范围：库被删除或权限被撤销时先提示重新选择，不自动改走默认公开库。
async function validateScopeForSend() {
  if (selectedMode.value === 'writing') return true
  if (kbScopeNeedsConfirm.value) {
    scopeError.value = '之前选择的知识库已失效或无访问权限，已移出问答范围。请确认新的检索范围后再提问。'
    return false
  }
  const ids = normalizeKbIds(kbScopeIds.value)
  if (!ids.length) {
    invalidScopeIds.value = []
    scopeError.value = ''
    return true
  }
  scopeValidating.value = true
  try {
    const list = await listKnowledgeBases()
    kbCatalog.value = Array.isArray(list) ? list : []
    kbCatalogLoaded.value = true
    const invalid = findInvalidKbIds(ids, kbCatalog.value)
    invalidScopeIds.value = invalid
    if (invalid.length) {
      scopeError.value = '所选知识库已失效或无访问权限，请重新选择检索范围后再提问。'
      scopePickerOpen.value = true
      return false
    }
    scopeError.value = ''
    return true
  } catch {
    // 范围校验请求失败时不阻断提问，由服务端 KbAccessService 做最终权限校验。
    return true
  } finally {
    scopeValidating.value = false
  }
}
const sourcesOpen = ref(false)
const sidebarOpen = ref(false)
const sidebarCollapsed = ref(false)
const SIDEBAR_WIDTH_KEY = 'policy_chat_sidebar_width_v1'
function readSidebarWidth() {
  try {
    const value = Number(window.localStorage.getItem(SIDEBAR_WIDTH_KEY))
    return Number.isFinite(value) && value >= 200 && value <= 360 ? Math.round(value) : 0
  } catch { return 0 }
}
const sidebarWidth = ref(readSidebarWidth())
const sidebarResizing = ref(false)
const shellStyle = computed(() => (sidebarWidth.value ? { '--sidebar-width': `${sidebarWidth.value}px` } : {}))
let sidebarDrag = null
function clampSidebarWidth(value) {
  return Math.min(360, Math.max(200, Math.round(value)))
}
function persistSidebarWidth() {
  try {
    if (sidebarWidth.value) window.localStorage.setItem(SIDEBAR_WIDTH_KEY, String(sidebarWidth.value))
  } catch { /* ignore */ }
}
function onSidebarResizeMove(event) {
  if (!sidebarDrag) return
  sidebarWidth.value = clampSidebarWidth(sidebarDrag.startWidth + (event.clientX - sidebarDrag.startX))
}
function stopSidebarResize() {
  if (!sidebarDrag) return
  sidebarDrag = null
  sidebarResizing.value = false
  document.body.style.userSelect = ''
  document.body.style.cursor = ''
  window.removeEventListener('pointermove', onSidebarResizeMove)
  window.removeEventListener('pointerup', stopSidebarResize)
  window.removeEventListener('pointercancel', stopSidebarResize)
  persistSidebarWidth()
}
function startSidebarResize(event) {
  if (event.button !== undefined && event.button !== 0) return
  const current = sidebarWidth.value || document.querySelector('.sidebar')?.getBoundingClientRect().width || 238
  sidebarDrag = { startX: event.clientX, startWidth: current }
  sidebarResizing.value = true
  document.body.style.userSelect = 'none'
  document.body.style.cursor = 'col-resize'
  window.addEventListener('pointermove', onSidebarResizeMove)
  window.addEventListener('pointerup', stopSidebarResize)
  window.addEventListener('pointercancel', stopSidebarResize)
}
function resetSidebarWidth() {
  stopSidebarResize()
  sidebarWidth.value = 0
  try { window.localStorage.removeItem(SIDEBAR_WIDTH_KEY) } catch { /* ignore */ }
}
function nudgeSidebarWidth(delta) {
  const current = sidebarWidth.value || document.querySelector('.sidebar')?.getBoundingClientRect().width || 238
  sidebarWidth.value = clampSidebarWidth(current + delta)
  persistSidebarWidth()
}
const historyQuery = ref('')
const historySearchOpen = ref(false)
const historySearchButton = ref(null)
const historySearchInput = ref(null)

function toggleHistorySearch() {
  if (historySearchOpen.value) {
    closeHistorySearch()
    return
  }
  historySearchOpen.value = true
  nextTick(() => historySearchInput.value?.focus())
}

function closeHistorySearch(restoreFocus = false) {
  historySearchOpen.value = false
  historyQuery.value = ''
  if (restoreFocus) nextTick(() => historySearchButton.value?.ref?.focus())
}
const sessions = ref([])
const accountSessions = ref([])
const favorites = ref([])
const favoritesView = ref('')
const favoritesFilter = ref('all')
const favoritesLoading = ref(false)
const favoritesManageMode = ref(false)
const batchSelectedIds = ref([])
const activeFavorite = ref(null)
const favoriteDetailLoading = ref(false)
const favoriteDetailNotice = ref('')
const renamingFavorite = ref(false)
const favoriteRenameTitle = ref('')
const favoriteTabs = [
  { value: 'all', label: '全部' },
  { value: 'qa', label: '快速回答' },
  { value: 'research', label: '深度思考' },
  { value: 'writing', label: '写作' }
]
const filteredFavorites = computed(() =>
  favoritesFilter.value === 'all'
    ? favorites.value
    : favorites.value.filter((item) => item.mode === favoritesFilter.value)
)
const allFilteredSelected = computed(
  () =>
    filteredFavorites.value.length > 0 &&
    filteredFavorites.value.every((item) => batchSelectedIds.value.includes(item.id))
)
const feedbacks = ref({})
const feedbackOpenIndex = ref(-1)
const feedbackForm = ref({ rating: 0, comment: '' })
const feedbackSubmitting = ref(false)
const selectionMode = ref(false)
const selectedMessageIds = ref([])
const saveFavoriteDialogOpen = ref(false)
const favoriteTitle = ref('')
const favoriteTitleInput = ref(null)
const favoriteSourceConversationId = ref('')
const historyMenuOpen = ref(false)
const historyMenuSessionId = ref('')
const historyMenuStyle = ref({})
const renameDialogOpen = ref(false)
const renameTitle = ref('')
const renameTitleInput = ref(null)
const renameError = ref('')
const renameSaving = ref(false)
const renamingSessionId = ref('')
const favoriteSaveError = ref('')
const favoriteSaving = ref(false)
const favoriteToast = ref('')
let favoriteToastTimer = null
const selectableMessages = computed(() =>
  messages.value.filter((message) => isSelectableMessage(message))
)
const selectedCount = computed(() => selectedMessageIds.value.length)
const allSelectableSelected = computed(
  () =>
    selectableMessages.value.length > 0 &&
    selectableMessages.value.every((message) =>
      selectedMessageIds.value.includes(message.id)
    )
)
const favoriteConversationDeleted = computed(
  () => !!activeFavorite.value && !favoriteConversationExists(activeFavorite.value)
)
const currentSession = computed(() => {
  const list = authUser.value ? accountSessions.value : sessions.value
  return list.find((session) => session.id === chatId.value)
})
const visibleSessions = computed(() => {
  const source = authUser.value ? accountSessions.value : sessions.value
  return [...source]
    .filter((session) => (session.title || '').includes(historyQuery.value.trim()))
    .sort(
      (left, right) =>
        new Date(right.updatedAt || 0).getTime() -
        new Date(left.updatedAt || 0).getTime()
    )
})
const historyBusy = ref(false)
const hasConversation = computed(() =>
  messages.value.some((message) => message.isUser)
)
const suggestions = [
  '北京市育儿补贴怎么申领？补贴标准是多少？',
  '2026年北京市汽车以旧换新补贴怎么申请？需要哪些材料？',
  '北京市高龄津贴发放方式有什么变化？调整后怎么领取？'
]
const writingSuggestions = [
  '起草一份社区政策宣讲会的通知',
  '整理一份政务服务窗口工作会议纪要',
  '起草一份关于开展便民服务活动的请示'
]
const currentSuggestions = computed(() =>
  selectedMode.value === 'writing' ? writingSuggestions : suggestions
)

function rememberTemporarySession() {
  if (authUser.value) return
  if (!messages.value.some((message) => message.isUser)) return
  const firstQuestion = messages.value.find((message) => message.isUser).content
  const entry = {
    id: chatId.value,
    title: firstQuestion.slice(0, 36),
    messages: messages.value,
    updatedAt: Date.now()
  }
  sessions.value = [
    entry,
    ...sessions.value.filter((session) => session.id !== entry.id)
  ].slice(0, 30)
}

async function selectSession(session) {
  stopGenerate()
  if (route.path !== '/') router.push('/')
  favoritesView.value = ''
  profileView.value = false
  accountMenuOpen.value = false
  activeFavorite.value = null
  exitSelectionMode()
  if (authUser.value) {
    if (historyBusy.value) return
    historyBusy.value = true
    try {
      const detail = await getConversation(session.id)
      chatId.value = detail.conversation.id
      const msgs = (detail.messages || []).map((message) => ({
        id: message.id,
        content: message.content,
        isUser: message.role === 'USER',
        mode: message.mode,
        enableWebSearch: message.enableWebSearch === true,
        sources: Array.isArray(message.sources) ? message.sources : [],
        steps: Array.isArray(message.steps) ? message.steps : [],
        time: message.createdAt
          ? new Date(message.createdAt).getTime()
          : Date.now(),
        elapsedSeconds:
          Number.isFinite(message.elapsedMs) && message.elapsedMs > 0
            ? Math.max(1, Math.round(message.elapsedMs / 1000))
            : 0,
        finished: true
      }))
      messages.value = msgs
      selectedMode.value =
        msgs.at(-1)?.mode || detail.conversation.mode || 'qa'
      webSearchEnabled.value = msgs.at(-1)?.enableWebSearch === true
      sourcesOpen.value = false
      sidebarOpen.value = false
      showScrollDown.value = false
      feedbackOpenIndex.value = -1
      scrollToBottom()
    } catch (error) {
      console.warn('加载历史会话失败', error?.response?.data?.message || error)
    } finally {
      historyBusy.value = false
    }
    return
  }
  rememberTemporarySession()
  chatId.value = session.id
  selectedMode.value = session.messages.at(-1)?.mode || 'qa'
  webSearchEnabled.value = session.messages.at(-1)?.enableWebSearch === true
  messages.value = JSON.parse(JSON.stringify(session.messages))
  sourcesOpen.value = false
  sidebarOpen.value = false
  showScrollDown.value = false
  scrollToBottom()
}

function closeHistoryMenu() {
  historyMenuOpen.value = false
  historyMenuSessionId.value = ''
}

function toggleHistoryMenu(session, event) {
  if (historyMenuOpen.value && historyMenuSessionId.value === session.id) {
    closeHistoryMenu()
    return
  }
  const rect = event.currentTarget.getBoundingClientRect()
  const menuWidth = 108
  historyMenuStyle.value = {
    position: 'fixed',
    top: `${Math.min(rect.bottom + 4, window.innerHeight - 124)}px`,
    left: `${Math.max(8, Math.min(rect.right - menuWidth, window.innerWidth - menuWidth - 8))}px`,
    width: `${menuWidth}px`
  }
  historyMenuSessionId.value = session.id
  historyMenuOpen.value = true
}

function deleteSessionLocally(session) {
  sessions.value = sessions.value.filter((item) => item.id !== session.id)
  if (chatId.value === session.id) handleNewChat()
}

async function deleteSessionFromMenu(session) {
  closeHistoryMenu()
  if (!authUser.value) {
    if (!window.confirm(`删除对话“${session.title}”吗？`)) return
    deleteSessionLocally(session)
    return
  }
  await deleteAccountSession(session)
}

async function deleteAccountSession(session) {
  if (!authUser.value) return
  if (!window.confirm(`删除对话“${session.title}”吗？`)) return
  try {
    await deleteConversation(session.id)
    accountSessions.value = accountSessions.value.filter(
      (item) => item.id !== session.id
    )
    if (chatId.value === session.id) handleNewChat()
  } catch (error) {
    console.warn('删除对话失败', error?.response?.data?.message || error)
  }
}

async function favoriteSession(session) {
  closeHistoryMenu()
  if (!authUser.value) {
    requireLogin('收藏对话')
    return
  }
  try {
    const detail = await getConversation(session.id)
    const ids = (detail.messages || [])
      .filter((message) => message?.id && message?.content)
      .map((message) => message.id)
    if (!ids.length) {
      showFavoriteToast('该对话暂无可收藏的消息')
      return
    }
    selectedMessageIds.value = ids
    favoriteSourceConversationId.value = session.id
    favoriteTitle.value = session.title || '收藏对话'
    favoriteSaveError.value = ''
    saveFavoriteDialogOpen.value = true
    nextTick(() => favoriteTitleInput.value?.focus())
  } catch (error) {
    showFavoriteToast(error?.response?.data?.message || '加载对话失败，请稍后重试。')
  }
}

function openRenameSession(session) {
  closeHistoryMenu()
  renamingSessionId.value = session.id
  renameTitle.value = session.title || ''
  renameError.value = ''
  renameDialogOpen.value = true
  nextTick(() => {
    renameTitleInput.value?.focus()
    renameTitleInput.value?.select?.()
  })
}

function closeRenameDialog() {
  if (renameSaving.value) return
  renameDialogOpen.value = false
  renamingSessionId.value = ''
  renameError.value = ''
}

async function confirmRenameSession() {
  if (renameSaving.value) return
  const title = String(renameTitle.value || '').trim()
  if (!title) {
    renameError.value = '请输入对话标题'
    return
  }
  const sessionId = renamingSessionId.value
  renameSaving.value = true
  renameError.value = ''
  try {
    if (authUser.value) {
      await renameConversation(sessionId, title)
      accountSessions.value = accountSessions.value.map((item) =>
        item.id === sessionId ? { ...item, title } : item
      )
    } else {
      sessions.value = sessions.value.map((item) =>
        item.id === sessionId ? { ...item, title } : item
      )
    }
    renameDialogOpen.value = false
    renamingSessionId.value = ''
    showFavoriteToast('对话已重命名')
  } catch (error) {
    renameError.value = error?.response?.data?.message || '重命名失败，请稍后重试。'
  } finally {
    renameSaving.value = false
  }
}

async function loadAccountConversations() {
  if (!authUser.value) {
    accountSessions.value = []
    return
  }
  try {
    const data = await getConversations()
    accountSessions.value = Array.isArray(data) ? data : []
  } catch {
    /* 保留当前列表，登录态过期由 auth/me 处理 */
  }
}

async function loadFavorites() {
  if (!authUser.value) {
    favorites.value = []
    return
  }
  try {
    const data = await getFavorites()
    favorites.value = Array.isArray(data) ? data : []
  } catch {
    /* 忽略单次加载失败 */
  }
}

async function loadFeedbacks() {
  if (!authUser.value) {
    feedbacks.value = {}
    return
  }
  try {
    const list = await getFeedbacks()
    const map = {}
    for (const item of list || []) map[item.messageId] = item
    feedbacks.value = map
  } catch {
    feedbacks.value = {}
  }
}

function syncAccountData() {
  if (authUser.value) {
    loadAccountConversations()
    loadFavorites()
    loadFeedbacks()
  } else {
    accountSessions.value = []
    favorites.value = []
    feedbacks.value = {}
    favoritesView.value = ''
    activeFavorite.value = null
    selectionMode.value = false
    selectedMessageIds.value = []
  }
}

function isSelectableMessage(msg) {
  return !!msg && !!msg.id && !!msg.content
}

function isMessageSelected(msg) {
  return !!msg?.id && selectedMessageIds.value.includes(msg.id)
}

function toggleMessageSelection(msg) {
  if (!isSelectableMessage(msg)) return
  selectedMessageIds.value = isMessageSelected(msg)
    ? selectedMessageIds.value.filter((id) => id !== msg.id)
    : [...selectedMessageIds.value, msg.id]
}

function toggleSelectAll() {
  selectedMessageIds.value = allSelectableSelected.value
    ? []
    : selectableMessages.value.map((message) => message.id)
}

function selectAllMessages() {
  selectedMessageIds.value = allSelectableSelected.value
    ? []
    : selectableMessages.value.map((message) => message.id)
}

function enterSelectionMode(preselectMsg) {
  if (!authUser.value) {
    requireLogin('收藏回答')
    return
  }
  if (connectionStatus.value === 'connecting') return
  favoritesView.value = ''
  feedbackOpenIndex.value = -1
  selectedMessageIds.value =
    preselectMsg && isSelectableMessage(preselectMsg) ? [preselectMsg.id] : []
  selectionMode.value = true
}

function exitSelectionMode() {
  selectionMode.value = false
  selectedMessageIds.value = []
  saveFavoriteDialogOpen.value = false
  favoriteSourceConversationId.value = ''
  favoriteSaveError.value = ''
}

function autoFavoriteTitle() {
  const selected = messages.value.filter((message) =>
    selectedMessageIds.value.includes(message.id)
  )
  const firstUser = selected.find((message) => message.isUser)
  const source = firstUser || selected[0]
  const text = (source?.content || '').replace(/\s+/g, ' ').trim()
  return text ? text.slice(0, 40) : '收藏对话'
}

function openSaveFavoriteDialog() {
  if (!authUser.value) {
    requireLogin('收藏回答')
    return
  }
  if (!selectedMessageIds.value.length) return
  favoriteSourceConversationId.value = chatId.value
  favoriteTitle.value = autoFavoriteTitle()
  favoriteSaveError.value = ''
  saveFavoriteDialogOpen.value = true
  nextTick(() => favoriteTitleInput.value?.focus())
}

async function confirmSaveFavorite() {
  if (favoriteSaving.value) return
  if (!selectedMessageIds.value.length) {
    favoriteSaveError.value = '请至少选择一条消息'
    return
  }
  favoriteSaving.value = true
  favoriteSaveError.value = ''
  try {
    const detail = await createFavorite(
      favoriteSourceConversationId.value || chatId.value,
      selectedMessageIds.value,
      favoriteTitle.value.trim()
    )
    favorites.value = [
      detail.summary,
      ...favorites.value.filter((item) => item.id !== detail.summary.id)
    ]
    exitSelectionMode()
    showFavoriteToast(`已收藏 ${detail.messages.length} 条消息`)
  } catch (error) {
    favoriteSaveError.value =
      error?.response?.data?.message || '保存收藏失败，请稍后重试。'
  } finally {
    favoriteSaving.value = false
  }
}

function showFavoriteToast(message) {
  favoriteToast.value = message
  if (favoriteToastTimer) clearTimeout(favoriteToastTimer)
  favoriteToastTimer = setTimeout(() => {
    favoriteToast.value = ''
  }, 2400)
}

function openFavorites() {
  if (!authUser.value) {
    requireLogin('收藏夹')
    return
  }
  accountMenuOpen.value = false
  if (route.name !== 'Favorites') router.push('/favorites')
  else openFavoritesList()
}

function openFavoritesList() {
  exitSelectionMode()
  profileView.value = false
  favoritesView.value = 'list'
  favoritesFilter.value = 'all'
  favoritesManageMode.value = false
  batchSelectedIds.value = []
  activeFavorite.value = null
  favoritesLoading.value = true
  loadFavorites().finally(() => {
    favoritesLoading.value = false
  })
}

function favoriteModeLabel(mode) {
  if (mode === 'research') return '深度思考'
  if (mode === 'writing') return '写作'
  return '快速回答'
}

function formatDate(value) {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return ''
  return date.toLocaleDateString('zh-CN', {
    year: 'numeric',
    month: 'long',
    day: 'numeric'
  })
}

function favoriteConversationExists(fav) {
  const conversationId = fav?.summary?.conversationId || fav?.conversationId
  return !!conversationId && accountSessions.value.some((s) => s.id === conversationId)
}

function onFavoriteCardClick(fav) {
  if (favoritesManageMode.value) {
    toggleBatchFavorite(fav.id)
    return
  }
  openFavoriteDetail(fav)
}

function toggleFavoritesManage() {
  favoritesManageMode.value = !favoritesManageMode.value
  batchSelectedIds.value = []
}

function toggleBatchFavorite(id) {
  batchSelectedIds.value = batchSelectedIds.value.includes(id)
    ? batchSelectedIds.value.filter((item) => item !== id)
    : [...batchSelectedIds.value, id]
}

function toggleSelectAllFavorites() {
  batchSelectedIds.value = allFilteredSelected.value
    ? []
    : filteredFavorites.value.map((item) => item.id)
}

async function deleteSelectedFavorites() {
  const ids = [...batchSelectedIds.value]
  if (!ids.length) return
  try {
    await batchDeleteFavorites(ids)
    favorites.value = favorites.value.filter((item) => !ids.includes(item.id))
    batchSelectedIds.value = []
    if (!favorites.value.length) favoritesManageMode.value = false
    showFavoriteToast(`已删除 ${ids.length} 条收藏`)
  } catch (error) {
    console.warn('批量删除收藏失败', error?.response?.data?.message || error)
  }
}

async function openFavoriteDetail(fav) {
  favoritesView.value = 'detail'
  activeFavorite.value = null
  favoriteDetailLoading.value = true
  favoriteDetailNotice.value = ''
  renamingFavorite.value = false
  try {
    activeFavorite.value = await getFavorite(fav.id)
  } catch (error) {
    favoritesView.value = 'list'
    showFavoriteToast(error?.response?.data?.message || '加载收藏失败')
  } finally {
    favoriteDetailLoading.value = false
  }
}

function backToFavorites() {
  favoritesView.value = 'list'
  activeFavorite.value = null
  favoriteDetailNotice.value = ''
  renamingFavorite.value = false
}

function startRenameFavorite() {
  if (!activeFavorite.value) return
  favoriteRenameTitle.value = activeFavorite.value.summary.title
  renamingFavorite.value = true
}

async function saveFavoriteRename() {
  const title = favoriteRenameTitle.value.trim()
  if (!title || !activeFavorite.value) return
  try {
    const summary = await renameFavorite(activeFavorite.value.summary.id, title)
    activeFavorite.value = { ...activeFavorite.value, summary }
    favorites.value = favorites.value.map((item) =>
      item.id === summary.id ? summary : item
    )
    renamingFavorite.value = false
  } catch (error) {
    favoriteDetailNotice.value =
      error?.response?.data?.message || '修改标题失败，请稍后重试。'
  }
}

async function continueFromFavorite(fav) {
  const detail = fav?.summary ? fav : null
  const conversationId = detail ? detail.summary.conversationId : fav?.conversationId
  if (!conversationId || (detail && !favoriteConversationExists(detail))) {
    favoriteDetailNotice.value = '原对话已删除，无法继续对话'
    return
  }
  try {
    const conversation = await getConversation(conversationId)
    chatId.value = conversation.conversation.id
    const msgs = (conversation.messages || []).map((message) => ({
      id: message.id,
      content: message.content,
      isUser: message.role === 'USER',
      mode: message.mode,
      enableWebSearch: message.enableWebSearch === true,
      sources: Array.isArray(message.sources) ? message.sources : [],
      steps: Array.isArray(message.steps) ? message.steps : [],
      time: message.createdAt ? new Date(message.createdAt).getTime() : Date.now(),
      finished: true
    }))
    messages.value = msgs
    selectedMode.value = msgs.at(-1)?.mode || conversation.conversation.mode || 'qa'
    webSearchEnabled.value = msgs.at(-1)?.enableWebSearch === true
    feedbackOpenIndex.value = -1
    favoritesView.value = ''
    activeFavorite.value = null
    favoriteDetailNotice.value = ''
    if (route.path !== '/') router.push('/')
    scrollToBottom()
  } catch (error) {
    favoriteDetailNotice.value =
      error?.response?.status === 404
        ? '原对话已删除，无法继续对话'
        : error?.response?.data?.message || '加载原对话失败，请稍后重试。'
  }
}

async function deleteActiveFavorite() {
  if (!activeFavorite.value) return
  const id = activeFavorite.value.summary.id
  try {
    await removeFavorite(id)
    favorites.value = favorites.value.filter((item) => item.id !== id)
    backToFavorites()
    showFavoriteToast('已取消收藏')
  } catch (error) {
    favoriteDetailNotice.value =
      error?.response?.data?.message || '取消收藏失败，请稍后重试。'
  }
}

function openFavoriteCitation(event, message, index) {
  const link = event.target.closest('a[data-evidence-target]')
  if (!link) return
  event.preventDefault()
  panelSources.value = answerSources(message)
  activeSource.value = link.dataset.evidenceId
  sourcesOpen.value = true
}

function feedbackFor(msg) {
  return msg?.id ? feedbacks.value[msg.id] : null
}

function openFeedback(msg, index) {
  if (!authUser.value) {
    requireLogin('回答反馈')
    return
  }
  if (!msg.id) {
    msg.error = '回答尚未保存，请重新生成后再反馈。'
    return
  }
  if (feedbackOpenIndex.value === index) {
    closeFeedback()
    return
  }
  const existing = feedbackFor(msg)
  feedbackOpenIndex.value = index
  feedbackForm.value = {
    rating: existing?.rating || 0,
    comment: existing?.comment || ''
  }
}

function closeFeedback() {
  feedbackOpenIndex.value = -1
  feedbackForm.value = { rating: 0, comment: '' }
}

async function submitFeedbackForm(msg) {
  if (!msg.id || !feedbackForm.value.rating || feedbackSubmitting.value) return
  feedbackSubmitting.value = true
  try {
    const saved = await submitFeedback(
      msg.id,
      feedbackForm.value.rating,
      feedbackForm.value.comment
    )
    feedbacks.value = { ...feedbacks.value, [saved.messageId]: saved }
    closeFeedback()
  } catch (error) {
    msg.error = error?.response?.data?.message || '反馈提交未完成，请稍后重试。'
  } finally {
    feedbackSubmitting.value = false
  }
}

function formatTime(value) {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return ''
  return date.toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit'
  })
}

function askSuggestion(question) {
  inputMessage.value = question
  if (selectedMode.value === 'writing') {
    writingTypePanelOpen.value = false
    nextTick(() => {
      handleInput()
      textareaRef.value?.focus()
    })
    return
  }
  sendMessage()
}

const panelSources = ref([])
const activeSource = ref('')

function answerSources(message) {
  return citedSources(message.content, message.sources)
}

const authUser = ref(null)
const accountMenuOpen = ref(false)
const accountAreaRef = ref(null)
const profileView = ref(false)
const profileForm = ref({ displayName: '', gender: 'UNKNOWN' })
const profileError = ref('')
const profileNotice = ref('')
const profileSaving = ref(false)
const avatarUploading = ref(false)
const avatarInputRef = ref(null)
const genderMenuOpen = ref(false)
const activeGenderIndex = ref(0)
const genderSelectRef = ref(null)
const genderTriggerRef = ref(null)
const genderMenuRef = ref(null)
const genderOptions = [
  { value: 'UNKNOWN', label: '保密' },
  { value: 'MALE', label: '男' },
  { value: 'FEMALE', label: '女' }
]
const loginFeature = ref('')
const loginMode = ref('login')
const loginForm = ref({ username: '', password: '' })
const loginError = ref('')
const loginSubmitting = ref(false)
const loginUsernameInput = ref(null)
const showPassword = ref(false)
const logoutConfirmOpen = ref(false)
const showLoginForm = computed(() => !authUser.value)
const loginTitle = computed(() => {
  if (!showLoginForm.value) return loginFeature.value ? loginFeature.value + '暂未开放' : ''
  return loginMode.value === 'register' ? '注册账号' : '登录账号'
})

function roleLabel(role) {
  return role === 'ADMIN' ? '管理员' : '普通用户'
}

function genderLabel(value) {
  return genderOptions.find((option) => option.value === value)?.label || '保密'
}

function openGenderMenu() {
  const index = genderOptions.findIndex((option) => option.value === profileForm.value.gender)
  activeGenderIndex.value = index >= 0 ? index : 0
  genderMenuOpen.value = true
  nextTick(() => genderMenuRef.value?.focus())
}

function closeGenderMenu(restoreFocus = false) {
  genderMenuOpen.value = false
  if (restoreFocus) nextTick(() => genderTriggerRef.value?.focus())
}

function toggleGenderMenu() {
  if (genderMenuOpen.value) closeGenderMenu()
  else openGenderMenu()
}

function moveGender(step) {
  const total = genderOptions.length
  activeGenderIndex.value = (activeGenderIndex.value + step + total) % total
}

function pickGender(index) {
  const option = genderOptions[index]
  if (option) profileForm.value.gender = option.value
  profileNotice.value = ''
  closeGenderMenu(true)
}

function notifyAuthChanged() {
  if (typeof window !== 'undefined') window.dispatchEvent(new CustomEvent('policy-auth-changed'))
}

function toAuthUser(data) {
  return {
    id: data.id,
    username: data.username,
    displayName: data.displayName || data.username,
    gender: data.gender || 'UNKNOWN',
    avatarUrl: data.avatarUrl || null,
    role: data.role || 'USER',
    createdAt: data.createdAt || null
  }
}

function displayNameOf(user) {
  return user?.displayName || user?.username || '用户'
}

function avatarSrc(user) {
  return user?.avatarUrl ? apiUrl(user.avatarUrl) : '/logo.svg'
}

function onAvatarError(event) {
  if (event?.target) event.target.src = '/logo.svg'
}

async function loadCurrentUser() {
  try {
    const data = await getCurrentUser()
    authUser.value = data?.authenticated ? toAuthUser(data) : null
  } catch {
    authUser.value = null
  }
}

function openProfileFromMenu() {
  accountMenuOpen.value = false
  if (route.path !== '/') router.push('/')
  favoritesView.value = ''
  activeFavorite.value = null
  exitSelectionMode()
  profileView.value = true
  profileError.value = ''
  profileNotice.value = ''
  genderMenuOpen.value = false
  profileForm.value = {
    displayName: displayNameOf(authUser.value),
    gender: authUser.value?.gender || 'UNKNOWN'
  }
  loadProfile()
}

async function loadProfile() {
  try {
    const profile = await getProfile()
    if (authUser.value) {
      authUser.value = {
        ...authUser.value,
        displayName: profile.displayName || profile.username,
        gender: profile.gender || 'UNKNOWN',
        avatarUrl: profile.avatarUrl || null,
        role: profile.role || 'USER',
        createdAt: profile.createdAt || authUser.value.createdAt
      }
    }
    profileForm.value = {
      displayName: profile.displayName || profile.username,
      gender: profile.gender || 'UNKNOWN'
    }
  } catch (error) {
    profileError.value =
      error?.response?.data?.message || '加载个人资料失败，请稍后重试。'
  }
}

function closeProfile() {
  profileView.value = false
  profileError.value = ''
  profileNotice.value = ''
  genderMenuOpen.value = false
}

async function saveProfile() {
  if (profileSaving.value) return
  profileError.value = ''
  profileNotice.value = ''
  const name = profileForm.value.displayName.trim()
  if (!name) {
    profileError.value = '请输入名称'
    return
  }
  profileSaving.value = true
  try {
    const profile = await updateProfile({
      displayName: name,
      gender: profileForm.value.gender
    })
    if (authUser.value) {
      authUser.value = {
        ...authUser.value,
        displayName: profile.displayName,
        gender: profile.gender,
        avatarUrl: profile.avatarUrl || authUser.value.avatarUrl
      }
    }
    profileNotice.value = '已保存'
  } catch (error) {
    profileError.value =
      error?.response?.data?.message || '保存失败，请稍后重试。'
  } finally {
    profileSaving.value = false
  }
}

function triggerAvatarUpload() {
  if (!avatarUploading.value) avatarInputRef.value?.click()
}

async function onAvatarSelected(event) {
  const file = event.target?.files?.[0]
  if (event.target) event.target.value = ''
  if (!file) return
  profileError.value = ''
  profileNotice.value = ''
  if (!['image/jpeg', 'image/png', 'image/webp'].includes(file.type)) {
    profileError.value = '仅支持 JPG、PNG、WebP 图片'
    return
  }
  if (file.size > 2 * 1024 * 1024) {
    profileError.value = '头像不能超过 2MB'
    return
  }
  avatarUploading.value = true
  try {
    const profile = await uploadAvatar(file)
    if (authUser.value) {
      authUser.value = {
        ...authUser.value,
        avatarUrl: profile.avatarUrl || null,
        displayName: profile.displayName || authUser.value.displayName
      }
    }
    profileNotice.value = '头像已更新'
  } catch (error) {
    profileError.value =
      error?.response?.data?.message || '头像上传失败，请稍后重试。'
  } finally {
    avatarUploading.value = false
  }
}

function openFavoritesFromMenu() {
  accountMenuOpen.value = false
  openFavorites()
}

function openAdmin() {
  accountMenuOpen.value = false
  window.open('/admin/', '_blank', 'noopener')
}

function chooseResearchMode() {
  if (connectionStatus.value === 'connecting') return
  if (!authUser.value) {
    requireLogin('深度分析')
    return
  }
  selectedMode.value = 'research'
}

function toggleResearch() {
  if (selectedMode.value === 'research') selectedMode.value = 'qa'
  else chooseResearchMode()
}

function openWriting() {
  if (connectionStatus.value === 'connecting') return
  if (selectedMode.value !== 'writing') {
    modeBeforeWriting.value = selectedMode.value
    selectedMode.value = 'writing'
    writingType.value = ''
  }
  writingTypePanelOpen.value = true
  sidebarOpen.value = false
  nextTick(() => {
    if (writingTypesListRef.value) writingTypesListRef.value.scrollLeft = 0
    updateWritingScroll()
  })
}

function pickWritingType(type) {
  writingType.value = type.id
  selectedMode.value = 'writing'
  writingTypePanelOpen.value = false
  nextTick(() => textareaRef.value?.focus())
}

function updateWritingScroll() {
  const el = writingTypesListRef.value
  if (!el) return
  const max = Math.max(0, el.scrollWidth - el.clientWidth)
  writingScroll.value = {
    left: el.scrollLeft > 2,
    right: el.scrollLeft < max - 2
  }
}

function scrollWritingTypes(direction) {
  const el = writingTypesListRef.value
  if (!el) return
  el.scrollBy({ left: direction * 380 })
}

function toggleWritingTypePanel() {
  writingTypePanelOpen.value = !writingTypePanelOpen.value
  if (writingTypePanelOpen.value) {
    nextTick(() => {
      if (writingTypesListRef.value) writingTypesListRef.value.scrollLeft = 0
      updateWritingScroll()
    })
  }
}

function clearWriting() {
  writingTypePanelOpen.value = false
  writingType.value = ''
  selectedMode.value =
    modeBeforeWriting.value === 'research' && !authUser.value
      ? 'qa'
      : modeBeforeWriting.value || 'qa'
}

function requireLogin(feature) {
  if (feature === '深度分析' && authUser.value) {
    chooseResearchMode()
    return true
  }
  loginFeature.value = feature
  loginMode.value = 'login'
  loginError.value = ''
  loginForm.value = { username: '', password: '' }
  showPassword.value = false
  return false
}
function focusLoginUsername() {
  if (showLoginForm.value) nextTick(() => loginUsernameInput.value?.focus())
}
watch(loginFeature, (feature) => {
  if (feature) focusLoginUsername()
})
function closeLogin() {
  if (loginSubmitting.value) return
  loginFeature.value = ''
  loginError.value = ''
  loginForm.value = { username: '', password: '' }
  showPassword.value = false
}
function toggleLoginMode() {
  loginMode.value = loginMode.value === 'register' ? 'login' : 'register'
  loginError.value = ''
  showPassword.value = false
  focusLoginUsername()
}
function openLogoutConfirm() {
  accountMenuOpen.value = false
  logoutConfirmOpen.value = true
}
function closeLogoutConfirm() {
  logoutConfirmOpen.value = false
}
async function confirmLogout() {
  logoutConfirmOpen.value = false
  await logout()
}
async function submitAuth() {
  if (loginSubmitting.value) return
  const username = loginForm.value.username.trim()
  const password = loginForm.value.password
  if (!username || !password) {
    loginError.value = '请输入用户名和密码'
    return
  }
  loginError.value = ''
  loginSubmitting.value = true
  try {
    const data =
      loginMode.value === 'register'
        ? await registerAccount(username, password)
        : await loginAccount(username, password)
    authUser.value = toAuthUser(data)
    notifyAuthChanged()
    const pending = loginFeature.value
    loginFeature.value = ''
    loginForm.value = { username: '', password: '' }
    showPassword.value = false
    syncAccountData()
    if (pending === '深度分析') {
      selectedMode.value = 'research'
      nextTick(() => textareaRef.value?.focus())
    } else if (pending === '收藏夹') {
      openFavorites()
    }
  } catch (error) {
    loginError.value =
      error?.response?.data?.message || '登录未完成，请检查网络后重试。'
  } finally {
    loginSubmitting.value = false
  }
}
async function logout() {
  stopGenerate()
  try {
    await logoutAccount()
  } catch {
    /* 网络异常也清理本地登录态，游客问答仍可用。 */
  }
  authUser.value = null
  notifyAuthChanged()
  accountMenuOpen.value = false
  profileView.value = false
  resetUploadTasks()
  applyKbScope([])
  refreshKbCatalog()
  syncAccountData()
  if (selectedMode.value === 'research') selectedMode.value = 'qa'
  handleNewChat()
}
function showSources(message, index, id = '') {
  panelSources.value = answerSources(message)
  activeSource.value = id || panelSources.value[0]?.id || ''
  sourcesOpen.value = true
}

function openCitation(event, message, index) {
  const link = event.target.closest('a[data-evidence-target]')
  if (!link) return
  event.preventDefault()
  showSources(message, index, link.dataset.evidenceId)
}

// ── 状态 ──────────────────────────────────────────────────
const messages = ref([])
const chatId = ref(crypto.randomUUID())
const connectionStatus = ref('disconnected')
const inputMessage = ref('')
const isInputFocused = ref(false)
const copiedIndex = ref(-1)
const showScrollDown = ref(false)

const scrollContainer = ref(null)
const messagesEnd = ref(null)
const textareaRef = ref(null)
const composerRef = ref(null)
let composerMotion

// 复用同一个输入框，在首页和对话布局切换时衔接它的位置。
watch(hasConversation, async (_, __, onCleanup) => {
  let cancelled = false
  onCleanup(() => { cancelled = true })
  const composer = composerRef.value
  const previous = composer?.getBoundingClientRect()
  composerMotion?.cancel()
  if (!previous || matchMedia('(prefers-reduced-motion: reduce)').matches) return

  await nextTick()
  if (cancelled || composer !== composerRef.value) return
  const current = composer.getBoundingClientRect()
  const offsetX = previous.left - current.left
  const offsetY = previous.top - current.top
  if (Math.abs(offsetX) < 1 && Math.abs(offsetY) < 1) return

  composerMotion = composer.animate([
    { transform: `translate(${offsetX}px, ${offsetY}px)` },
    { transform: 'translate(0, 0)' }
  ], { duration: 240, easing: 'cubic-bezier(0.22, 1, 0.36, 1)' })
})


let eventSource = null

function webSearchFailed(message) {
  const searches = message.steps?.filter((step) => step.name === 'web_search') || []
  return searches.some((step) => step.status === 'FAILED') &&
    !searches.some((step) => step.status === 'COMPLETED')
}

// ── 消息管理 ──────────────────────────────────────────────
const addMessage = (content, isUser) => {
  messages.value.push({
    content,
    isUser,
    mode: selectedMode.value,
    enableWebSearch: selectedMode.value !== 'writing' && webSearchEnabled.value,
    sources: [],
    time: Date.now()
  })
}

// ── 发送消息（SSE 调用，保留原有逻辑）────────────────────
const sendMessage = async (repeat = false) => {
  if (!inputMessage.value.trim() || connectionStatus.value === 'connecting' || scopeValidating.value)
    return
  if (selectedMode.value === 'research' && !authUser.value) {
    requireLogin('深度分析')
    return
  }
  if (selectedMode.value !== 'writing') {
    const scopeOk = await validateScopeForSend()
    if (!scopeOk) return
    if (!inputMessage.value.trim() || connectionStatus.value === 'connecting') return
  }

  const text = inputMessage.value.trim()
  const requestMode = selectedMode.value
  const requestKbIds = requestMode === 'writing' ? [] : [...kbScopeIds.value]
  if (repeat !== true) addMessage(text, true)
  inputMessage.value = ''

  nextTick(() => {
    if (textareaRef.value) textareaRef.value.style.height = 'auto'
  })

  if (eventSource) eventSource.close()

  const requestChatId = chatId.value
  const requestWebSearch = requestMode !== 'writing' && webSearchEnabled.value
  const aiMessageIndex = messages.value.length
  addMessage('', false)

  connectionStatus.value = 'connecting'
  const stream =
    requestMode === 'research'
      ? chatWithResearchAgent(text, undefined, requestChatId, requestWebSearch, requestKbIds)
      : requestMode === 'writing'
        ? chatWithWriting(text, undefined, requestChatId, writingType.value || undefined)
        : chatWithPolicyApp(text, requestChatId, undefined, requestWebSearch, requestKbIds)
  eventSource = stream
  const isCurrent = () =>
    eventSource === stream && chatId.value === requestChatId
  rememberTemporarySession()

  stream.addEventListener('queue', (event) => {
    if (!isCurrent()) return
    const message = messages.value[aiMessageIndex]
    if (!message) return
    try {
      const data = JSON.parse(event.data)
      if (data?.type !== 'QUEUED') return
      const ahead = Math.max(0, Number(data.ahead) || 0)
      message.queue = {
        ahead,
        position: Math.max(1, Number(data.position) || ahead + 1),
        waitLimitSeconds: Number(data.waitLimitSeconds) || 0
      }
    } catch {
      /* 排队状态处理失败时不影响后续生成 */
    }
  })

  stream.addEventListener('run', () => {
    if (!isCurrent()) return
    const message = messages.value[aiMessageIndex]
    if (message) message.queue = null
  })

  stream.addEventListener('step', (event) => {
    if (!isCurrent()) return
    const message = messages.value[aiMessageIndex]
    if (!message) return
    let step
    try {
      step = JSON.parse(event.data)
    } catch {
      return
    }
    if (!step?.id || !step?.type) return
    message.steps ||= []
    const existingIndex = message.steps.findIndex((item) => item.id === step.id)
    if (existingIndex >= 0) {
      message.steps[existingIndex] = { ...message.steps[existingIndex], ...step }
    } else {
      message.steps.push(step)
    }
  })

  if (requestMode === 'research') {
    stream.addEventListener('research_step', (event) => {
      if (!isCurrent()) return
      const message = messages.value[aiMessageIndex]
      if (!message) return
      let step
      try {
        step = JSON.parse(event.data)
      } catch {
        return
      }
      if (
        !Number.isInteger(step?.round) || step.round < 1 ||
        !['SEARCHING', 'ROUND_RESULT', 'FINISHED'].includes(step.stage)
      ) return
      message.researchSteps ||= []
      message.researchSteps.push({
        stage: step.stage,
        round: step.round,
        query: typeof step.query === 'string' ? step.query : '',
        added: Array.isArray(step.addedChunkIds) ? step.addedChunkIds.length : 0,
        outcome: typeof step.outcome === 'string' ? step.outcome : ''
      })
    })
  }

  stream.addEventListener('sources', (event) => {
    if (!isCurrent()) return
    if (aiMessageIndex < messages.value.length) {
      try {
        const sources = JSON.parse(event.data)
        messages.value[aiMessageIndex].sources = Array.isArray(sources)
          ? sources
          : []
      } catch {
        messages.value[aiMessageIndex].error =
          '依据资料未能读取，请重新生成或打开官方来源核对。'
      }
    }
  })

  stream.addEventListener('persisted', (event) => {
    if (!isCurrent()) return
    try {
      const saved = JSON.parse(event.data)
      if (aiMessageIndex < messages.value.length)
        messages.value[aiMessageIndex].id = saved.assistantMessageId
      for (let i = aiMessageIndex - 1; i >= 0; i--) {
        if (messages.value[i].isUser) {
          if (!messages.value[i].id)
            messages.value[i].id = saved.userMessageId
          break
        }
      }
    } catch {
      /* 忽略持久化事件解析失败，前端仍可通过历史列表查看 */
    }
  })

  stream.addEventListener('done', (event) => {
    if (!isCurrent()) return
    const message = messages.value[aiMessageIndex]
    if (message) message.queue = null
    let elapsedMs = 0
    try {
      const done = JSON.parse(event.data)
      const { status } = done
      elapsedMs = Number(done?.elapsedMs) || 0
      if (!['COMPLETED', 'FINISHED'].includes(status) && !message.error) {
        if (status === 'STEP_LIMIT')
          message.error = '本次分析达到步骤上限，可以缩小范围后继续提问。'
        else if (status === 'INCOMPLETE')
          message.error = '回答生成中断，已保留已生成的内容。可以重新生成。'
        else if (status === 'TIMED_OUT')
          message.error = '本次回答超时，未生成完整内容，请稍后重试或缩小范围。'
        else if (status === 'CANCELLED')
          message.error = '本次回答已取消，已收到的内容已保留。'
        else if (status === 'FAILED')
          message.error = '本次回答生成失败，请核对已收到的内容后重试。'
        else
          message.error = '本次回答未完成，请核对已收到的内容后重试。'
      }
    } catch {
      message.error ||= '运行状态读取失败，请重试。'
    }
    message.elapsedSeconds = elapsedMs > 0
      ? Math.max(1, Math.round(elapsedMs / 1000))
      : Math.max(1, Math.round((Date.now() - message.time) / 1000))
    message.finished = true
    connectionStatus.value = 'disconnected'
    stream.close()
    rememberTemporarySession()
    if (authUser.value) loadAccountConversations()
  })

  stream.onmessage = (event) => {
    if (!isCurrent()) return
    const data = event.data
    if (data && data !== '[DONE]') {
      if (aiMessageIndex < messages.value.length) {
        try {
          const parsed = JSON.parse(data)
          if (parsed?.type === 'error') {
            messages.value[aiMessageIndex].queue = null
            messages.value[aiMessageIndex].error = parsed.message
          } else messages.value[aiMessageIndex].content += data
        } catch {
          messages.value[aiMessageIndex].content += data
        }
      }
    }
    if (data === '[DONE]') {
      connectionStatus.value = 'disconnected'
      if (messages.value[aiMessageIndex]) messages.value[aiMessageIndex].queue = null
      stream.close()
      rememberTemporarySession()
    }
  }

  stream.onerror = (error) => {
    if (!isCurrent()) return
    console.error('SSE Error:', error)
    if (messages.value[aiMessageIndex]) {
      messages.value[aiMessageIndex].queue = null
      messages.value[aiMessageIndex].error =
        '连接已中断，请检查服务后重新生成。已收到的内容已保留。'
    }
    connectionStatus.value = 'error'
    stream.close()
    rememberTemporarySession()
    if (requestMode === 'research') {
      loadCurrentUser().then(() => {
        if (!authUser.value && messages.value[aiMessageIndex])
          messages.value[aiMessageIndex].error =
            '登录状态已失效，请重新登录后再试。'
      })
    }
  }

  nextTick(() => scrollToBottom())
}

// ── 停止生成 ──────────────────────────────────────────────
const stopGenerate = () => {
  if (eventSource) eventSource.close()
  eventSource = null
  const last = messages.value.at(-1)
  if (last && !last.isUser && connectionStatus.value === 'connecting') {
    last.queue = null
    last.stopped = true
    last.finished = true
    last.elapsedSeconds = Math.max(1, Math.round((Date.now() - last.time) / 1000))
  }
  connectionStatus.value = 'disconnected'
  rememberTemporarySession()
}

// ── 重新生成 ──────────────────────────────────────────────
const regenerate = () => {
  if (connectionStatus.value === 'connecting') return
  const lastUserMsg = [...messages.value].reverse().find((m) => m.isUser)
  if (!lastUserMsg) return
  const lastIndex = messages.value.length - 1
  if (!messages.value[lastIndex].isUser) messages.value.splice(lastIndex, 1)
  selectedMode.value = lastUserMsg.mode || 'qa'
  webSearchEnabled.value = lastUserMsg.enableWebSearch === true
  inputMessage.value = lastUserMsg.content
  sendMessage(true)
}

// ── 键盘 / 高度 ────────────────────────────────────────────
const handleKeydown = (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
    e.preventDefault()
    sendMessage()
  }
}

const handleInput = () => {
  const ta = textareaRef.value
  if (!ta) return
  ta.style.height = 'auto'
  ta.style.height = Math.min(ta.scrollHeight, 160) + 'px'
}

// ── 滚动 ──────────────────────────────────────────────────
const scrollToBottom = () => {
  nextTick(() => {
    scrollContainer.value?.scrollTo({ top: scrollContainer.value.scrollHeight })
  })
}

const handleScroll = () => {
  const sc = scrollContainer.value
  if (sc)
    showScrollDown.value =
      sc.scrollHeight - sc.scrollTop - sc.clientHeight > 300
}

// ── 复制 ──────────────────────────────────────────────────
const copyMessage = async (msg, index) => {
  try {
    await navigator.clipboard.writeText(
      answerWithSources(msg.content, msg.sources)
    )
    copiedIndex.value = index
    setTimeout(() => {
      copiedIndex.value = -1
    }, 2000)
  } catch {
    msg.error = '复制未完成，请手动选择回答与依据。'
  }
}

// ── 导航 ──────────────────────────────────────────────────

const handleNewChat = () => {
  stopGenerate()
  if (route.path !== '/') router.push('/')
  favoritesView.value = ''
  profileView.value = false
  accountMenuOpen.value = false
  activeFavorite.value = null
  exitSelectionMode()
  rememberTemporarySession()
  messages.value = []
  selectedMode.value = 'qa'
  webSearchEnabled.value = false
  writingType.value = ''
  writingTypePanelOpen.value = false
  connectionStatus.value = 'disconnected'
  sourcesOpen.value = false
  chatId.value = crypto.randomUUID()
  sidebarOpen.value = false
  nextTick(() => textareaRef.value?.focus())
}

// 新内容到达时跟随到底部，向上阅读时不抢滚动。
watch(
  () => messages.value.at(-1)?.content,
  () => {
    if (!showScrollDown.value)
      nextTick(() => {
        if (scrollContainer.value)
          scrollContainer.value.scrollTop = scrollContainer.value.scrollHeight
      })
  }
)

// ── 生命周期 ──────────────────────────────────────────────
function handleDocumentClick(event) {
  if (accountMenuOpen.value && !accountAreaRef.value?.contains(event.target)) {
    accountMenuOpen.value = false
  }
  if (scopePickerOpen.value && !scopeAreaRef.value?.contains(event.target)) {
    scopePickerOpen.value = false
  }
  if (historyMenuOpen.value) closeHistoryMenu()
  if (genderMenuOpen.value && !genderSelectRef.value?.contains(event.target)) {
    genderMenuOpen.value = false
  }
}

function handleGlobalKeydown(event) {
  if (event.key !== 'Escape') return
  if (scopePickerOpen.value) {
    scopePickerOpen.value = false
    return
  }
  if (logoutConfirmOpen.value) {
    logoutConfirmOpen.value = false
    return
  }
  if (historyMenuOpen.value) {
    closeHistoryMenu()
    return
  }
  if (renameDialogOpen.value) {
    closeRenameDialog()
    return
  }
  if (genderMenuOpen.value) {
    closeGenderMenu(true)
    return
  }
  if (loginFeature.value && !loginSubmitting.value) closeLogin()
}

let authLoaded = false
function syncRouteView() {
  if (route.name === 'KnowledgeBases') {
    favoritesView.value = ''
    profileView.value = false
    activeFavorite.value = null
    return
  }
  if (route.name === 'Favorites') {
    profileView.value = false
    if (authUser.value) openFavoritesList()
    else if (authLoaded) {
      router.replace('/')
      requireLogin('收藏夹')
    }
    return
  }
  if (favoritesView.value) {
    favoritesView.value = ''
    activeFavorite.value = null
  }
}
watch(() => route.name, syncRouteView, { immediate: true })
watch(authUser, (next, prev) => {
  const nextId = next?.id || ''
  const prevId = prev?.id || ''
  if (nextId) syncUploadTasksAccount(nextId).catch(() => {})
  else resetUploadTasks()
  // 切换账号时清理上一账号的显式检索范围，普通入口恢复默认公开库。
  if (prevId && nextId !== prevId) applyKbScope([])
  refreshKbCatalog()
})
watch(authUser, () => { if (route.name === 'Favorites') syncRouteView() })
// 「在此库提问」：知识库页先写入范围，再带 newChat 回到会话页，这里开启新对话。
watch(
  () => [route.path, route.query.newChat],
  () => {
    if (route.path === '/' && route.query.newChat) {
      handleNewChat()
      syncScopeFromStorage()
      router.replace({ path: '/' })
    }
  },
  { immediate: true }
)

onMounted(() => {
  chatId.value = crypto.randomUUID()
  loadCurrentUser().then(() => {
    authLoaded = true
    if (authUser.value) {
      syncAccountData()
      syncUploadTasksAccount(authUser.value.id).catch(() => {})
    } else {
      resetUploadTasks()
    }
    syncScopeFromStorage()
    syncRouteView()
  })
  loadWritingTypes()
  document.addEventListener('click', handleDocumentClick)
  window.addEventListener('keydown', handleGlobalKeydown)
  window.addEventListener(KB_SCOPE_CHANGE_EVENT, handleScopeChangeEvent)
  // 只清理旧版游客记录，其他业务存储保持原样。
  try {
    localStorage.removeItem('policyChatSessions')
    localStorage.removeItem('policyActiveChatId')
    sessionStorage.removeItem('chatId')
  } catch {
    /* 存储不可用不影响临时问答。 */
  }
  sessionStorage.removeItem('initMode')
  sessionStorage.removeItem('initModel')
  sessionStorage.removeItem('initQuestion')
})

onBeforeUnmount(() => {
  stopSidebarResize()
  composerMotion?.cancel()
  stopGenerate()
  document.removeEventListener('click', handleDocumentClick)
  window.removeEventListener('keydown', handleGlobalKeydown)
  window.removeEventListener(KB_SCOPE_CHANGE_EVENT, handleScopeChangeEvent)
})
</script>
<style scoped>
.sidebar-brand {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 20px;
}
.sidebar-brand .brand {
  text-align: left;
  padding: 4px 5px;
  background: transparent;
}
.toggle-sidebar,
.mobile-menu {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  padding: 0;
  border-radius: 8px;
  background: transparent;
  color: #5a6479;
}
.toggle-sidebar:hover,
.mobile-menu:hover {
  background: #f1f3f8;
  color: #25334f;
}
.toggle-sidebar svg,
.mobile-menu svg,
.new-chat svg,
.feature-nav svg {
  width: 18px;
  height: 18px;
  flex-shrink: 0;
}
.sidebar-track {
  display: grid;
  flex: none;
  grid-template-columns: var(--sidebar-width);
  grid-template-rows: minmax(0, 1fr);
  min-width: 0;
  min-height: 0;
  overflow: clip;
  transition: grid-template-columns 240ms var(--chat-ease);
}
.sidebar-collapsed .sidebar-track {
  grid-template-columns: 0;
}
.sidebar-collapsed .sidebar {
  visibility: hidden;
  transition: visibility 0s linear 240ms;
}
.feature-nav {
  margin-top: 4px;
  display: grid;
}
.feature-nav button {
  display: flex;
  align-items: center;
  gap: 9px;
  min-height: 38px;
  background: transparent;
  padding: 8px 10px;
  text-align: left;
  color: var(--ink);
  font-size: 14px;
  font-weight: 400;
}
.feature-nav button:hover {
  background: #eef2f8;
  border-radius: 8px;
}
.header-actions {
  display: flex;
  align-items: center;
  gap: 22px;
}
.login-button {
  background: #2563eb;
  color: white;
  padding: 8px 22px;
  border-radius: 9px;
  font-size: 12px;
}
.account-name {
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
  color: #334155;
}
.logout-button {
  background: transparent;
  color: #64748b;
  padding: 8px 4px;
  font-size: 12px;
}
.logout-button:hover {
  color: #2563eb;
}
.header-title {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}
.header-title small {
  color: #94a3b8;
  font-size: 10px;
}
.messages-inner {
  width: min(100%, 1380px);
  padding: 38px 7% 20px;
}
.markdown-body {
  font-size: 15px;
  color: #334155;
  line-height: 1.9;
}
.markdown-body :deep(h2),
.markdown-body :deep(h3) {
  color: #1e293b;
}
.markdown-body :deep(strong) {
  color: #1e293b;
}
@media (max-width: 760px) {
  .toggle-sidebar {
    display: none;
  }
  .header-actions {
    gap: 12px;
  }
  .login-button {
    padding: 7px 15px;
  }
  .messages-inner {
    padding-inline: 20px;
  }
}

.mode-picker {
  position: relative;
  display: flex;
  align-items: center;
  gap: 8px;
}
.mode-trigger {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  border-radius: 8px;
  background: #f1f5f9;
  color: #334155;
  font-size: 13px;
}
.mode-trigger:hover {
  background: #eaf1ff;
  color: #2563eb;
}
.mode-trigger[aria-pressed='true'] {
  background: #dbeafe;
  color: #1d4ed8;
}
.mode-trigger:focus-visible {
  outline: 2px solid #2563eb;
  outline-offset: 2px;
}
.web-search-notice {
  margin: 0 0 8px;
  color: #92400e;
  font-size: 13px;
}
.mode-trigger:disabled {
  cursor: default;
}
.writing-types-panel {
  position: relative;
  width: 100%;
  margin-bottom: 12px;
  padding: 14px 18px;
  border: 1px solid #e8ecf3;
  border-radius: 20px;
  background: #fff;
  box-shadow: 0 6px 24px #0f172a0a;
}
.writing-types-list {
  display: flex;
  gap: 12px;
  overflow-x: auto;
  scroll-behavior: smooth;
  scrollbar-width: none;
  padding: 2px;
}
.writing-types-list::-webkit-scrollbar {
  display: none;
}
.writing-type-card {
  flex: 0 0 180px;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 7px;
  padding: 15px 16px;
  border-radius: 12px;
  border: 1px solid #e5e9f1 !important;
  background: #fff;
  text-align: left;
  transition:
    border-color 0.15s,
    background 0.15s;
}
.writing-type-card:hover,
.writing-type-card.active {
  border-color: #cbd5e1 !important;
  background: #f5f6f8;
}
.writing-type-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.writing-type-icon {
  display: grid;
  place-items: center;
  width: 20px;
  height: 20px;
  color: #2563eb;
  font-size: 15px;
  line-height: 1;
}
.writing-type-card strong {
  font-size: 14px;
  font-weight: 600;
  color: #1e293b;
}
.writing-type-card small {
  font-size: 12px;
  color: #64748b;
  line-height: 1.5;
}
.writing-types-arrow {
  position: absolute;
  top: 50%;
  z-index: 2;
  width: 28px;
  height: 28px;
  display: grid;
  place-items: center;
  padding: 0;
  border-radius: 50%;
  border: 1px solid #e5e9f1 !important;
  background: #fff;
  color: #475569;
  font-size: 20px;
  line-height: 1;
  box-shadow: 0 2px 8px #0f172a14;
  transform: translateY(-50%);
  cursor: pointer;
}
.writing-types-arrow.left {
  left: -10px;
}
.writing-types-arrow.right {
  right: -10px;
}
.writing-types-arrow:hover:not(:disabled) {
  color: #2563eb;
  border-color: #93b4f5 !important;
}
.writing-types-arrow:disabled {
  opacity: 0;
  pointer-events: none;
}
.writing-chip {
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 2px 4px 2px 8px;
  border-radius: 8px;
  background: #eaf1ff;
  color: #2563eb;
  border: 1px solid #c7d7f5;
}
.writing-chip-label {
  display: flex;
  align-items: center;
  gap: 5px;
  padding: 4px 2px;
  background: transparent;
  color: inherit;
  font-size: 12px;
}
.writing-chip-type {
  color: #475569;
  font-size: 11px;
}
.writing-chip-close {
  background: transparent;
  color: #64748b;
  font-size: 15px;
  line-height: 1;
  padding: 0 4px;
}
.writing-chip-close:hover {
  color: #dc2626;
}
.mode-hint {
  font-size: 10px;
  color: #94a3b8;
}
@media (max-width: 760px) {
  .mode-hint {
    display: none;
  }
  .writing-types-panel {
    padding: 12px 14px;
    border-radius: 16px;
  }
  .writing-type-card {
    flex-basis: 160px;
  }
  .writing-types-arrow.left {
    left: -6px;
  }
  .writing-types-arrow.right {
    right: -6px;
  }
}

.chat-shell {
  --accent: #2563eb;
  --sidebar-width: 238px;
  --chat-ease: cubic-bezier(0.22, 1, 0.36, 1);
  --ink: #202124;
  --muted-ink: #666b73;
  display: flex;
  width: 100%;
  height: 100dvh;
  min-height: 0;
  overflow: hidden;
  color: var(--ink);
  background: #fff;
  font-family: var(--policy-chat-font);
  font-size: 15px;
}
.chat-shell button,
.chat-shell input,
.chat-shell textarea {
  font-family: inherit;
}
.chat-shell button {
  border: 0;
  box-shadow: none;
}
.sidebar {
  width: var(--sidebar-width);
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: #f7f8fa;
  border-right: 1px solid #eceff4;
  padding: 14px 10px 10px;
}
.brand {
  display: flex;
  gap: 7px;
  align-items: center;
  color: #2858c9;
}
.brand-logo {
  width: 25px;
  height: 25px;
  flex-shrink: 0;
  border-radius: 8px;
  object-fit: cover;
}
.brand strong {
  display: block;
  font-size: 18px;
  letter-spacing: normal;
}
.new-chat.el-button {
  justify-content: flex-start;
  gap: 3px;
  width: 100%;
  height: 38px;
  padding: 0 10px;
  border-radius: 8px;
  background: #eceff5;
  color: var(--ink);
  font-size: 14px;
  font-weight: 500;
}
.new-chat.el-button:hover {
  background: #e5eaf4;
  color: var(--accent);
}
.sidebar-search-button.el-button,
.sidebar-help {
  display: inline-grid;
  place-items: center;
  flex: none;
  width: 32px;
  height: 32px;
  margin: 0;
  padding: 0;
  border-radius: 8px;
  color: #68778e;
  font-size: 17px;
}

.sidebar-search-button.el-button:hover,
.sidebar-search-button.el-button[aria-expanded="true"],
.sidebar-help:hover {
  background: #eaf0f9;
  color: #2858c9;
}

.history-search {
  margin: 12px 2px 0;
  --el-input-height: 36px;
  --el-input-border-radius: 8px;
  --el-input-border-color: #e5e9f1;
  --el-input-focus-border-color: #93b4f5;
  --el-input-placeholder-color: #75849b;
}
.history-search :deep(.el-input__inner) {
  font-size: 13px;
}
.history-heading {
  padding: 19px 8px 8px;
  color: var(--muted-ink);
  font-size: 13px;
}
.history-login.el-button {
  width: 100%;
  height: 32px;
  margin: 3px 0 6px;
  background: #e8f1ff;
  color: #2b56c9;
  font-size: 13px;
}
.history-login.el-button:hover {
  background: #dce9ff;
  color: #214ab9;
}
.sidebar > :not(.history-list) {
  flex: none;
}
.history-list {
  flex: 1;
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}
.history-item {
  display: flex;
  align-items: center;
  width: 100%;
  text-align: left;
  padding: 11px 12px;
  border-radius: 8px;
  background: transparent;
  color: var(--ink);
  font-size: 14px;
  font-weight: 400;
}
.history-item span:last-child {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.history-item:hover {
  background: #eef2f8;
}
.history-row {
  position: relative;
  margin-bottom: 4px;
}
.history-row .history-item {
  width: 100%;
  padding-right: 38px;
}
.history-row.active .history-item {
  background: #eaf1ff;
  color: #2563eb;
}
.history-more {
  position: absolute;
  right: 7px;
  top: 50%;
  transform: translateY(-50%);
  width: 24px;
  height: 24px;
  display: grid;
  place-items: center;
  padding: 0;
  border-radius: 7px;
  background: #e8edf5;
  color: #5b6577;
  font-size: 16px;
  font-weight: 700;
  line-height: 1;
  opacity: 0;
  transition: opacity 0.15s, background 0.15s;
}
.history-row:hover .history-more,
.history-row.active .history-more,
.history-more:focus-visible,
.history-more.open {
  opacity: 1;
}
@media (hover: none) {
  .history-more { opacity: 1; }
}
.history-more:hover,
.history-more.open {
  background: #dde5f0;
  color: #27364f;
}
.history-menu {
  z-index: 90;
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 6px;
  border-radius: 12px;
  background: #fff;
  box-shadow: 0 8px 26px #0f172a24, 0 1px 3px #0f172a14;
}
.history-menu button {
  width: 100%;
  padding: 8px 12px;
  border-radius: 8px;
  background: transparent;
  color: #1f2937;
  font-size: 14px;
  text-align: left;
  line-height: 1.4;
}
.history-menu button:hover {
  background: #f3f5f9;
}
.history-menu button.danger {
  color: #dc2626;
}
.history-menu button.danger:hover {
  background: #fef2f2;
}
.favorite-count {
  margin-left: auto;
  min-width: 18px;
  padding: 1px 6px;
  border-radius: 999px;
  background: #eaf1ff;
  color: #2563eb;
  font-size: 10px;
  text-align: center;
}
.history-empty {
  padding: 12px 10px;
  color: #94a3b8;
  font-size: 12px;
  line-height: 1.8;
}
.history-error {
  font-size: 11px;
  color: #dc2626;
  padding: 8px;
}
.sidebar-footer {
  padding-top: 8px;
}
.chat-workspace {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  position: relative;
  background: #fff;
}
.workspace-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  height: 58px;
  flex-shrink: 0;
  border-bottom: 1px solid #edf0f5;
  padding: 0 22px;
}
.header-left {
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 12px;
}
.session-title {
  font-size: 14px;
  color: var(--ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.home-link {
  flex-shrink: 0;
  font-size: 13px;
  color: #57637a;
}
.home-link:hover {
  color: var(--accent);
}
.mobile-menu,
.sidebar-scrim {
  display: none;
}
.conversation-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  overscroll-behavior: contain;
  scroll-behavior: smooth;
}
.conversation-scroll::-webkit-scrollbar,
.history-list::-webkit-scrollbar {
  width: 6px;
}
.conversation-scroll::-webkit-scrollbar-thumb,
.history-list::-webkit-scrollbar-thumb {
  background: #cbd5e1;
  border-radius: 8px;
}
.messages-inner {
  width: min(100%, 880px);
  margin: 0 auto;
  padding: 36px 20px 16px;
}
.message-row {
  margin-bottom: 30px;
  min-width: 0;
}
.row-user {
  display: flex;
  justify-content: flex-end;
}
.user-bubble {
  max-width: 78%;
  padding: 16px 24px;
  border-radius: 22px 22px 6px 22px;
  background: #edf4ff;
  color: #1a1c1f;
  font-size: 17px;
  line-height: 1.65;
  letter-spacing: 0.2px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.markdown-body {
  color: #1a1c1f;
  font-size: 17px;
  line-height: 1.9;
  letter-spacing: 0.1px;
  overflow-wrap: anywhere;
}
.markdown-body :deep(p) {
  margin: 0 0 16px;
}
.markdown-body :deep(p:last-child) {
  margin-bottom: 0;
}
.markdown-body :deep(h1),
.markdown-body :deep(h2),
.markdown-body :deep(h3),
.markdown-body :deep(h4),
.markdown-body :deep(h5),
.markdown-body :deep(h6) {
  margin: 26px 0 14px;
  color: #111214;
  line-height: 1.45;
  font-weight: 700;
}
.markdown-body :deep(h1) {
  font-size: 24px;
}
.markdown-body :deep(h2) {
  font-size: 21px;
}
.markdown-body :deep(h3) {
  font-size: 18px;
}
.markdown-body :deep(h4) {
  font-size: 16px;
}
.markdown-body :deep(strong) {
  font-weight: 700;
  color: #111214;
}
.markdown-body :deep(ul),
.markdown-body :deep(ol) {
  margin: 12px 0 18px;
  padding-left: 24px;
}
.markdown-body :deep(li) {
  margin: 8px 0;
  padding-left: 3px;
}
.markdown-body :deep(li p) {
  margin: 6px 0;
}
.markdown-body :deep(li ul),
.markdown-body :deep(li ol) {
  margin: 5px 0 10px;
}
.markdown-body :deep(a) {
  color: #2563eb;
}
.markdown-body :deep(a:hover) {
  text-decoration: underline;
}
.markdown-body :deep(.mermaid-diagram) {
  margin: 14px 0;
  padding: 14px;
  overflow-x: auto;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  background: #fff;
}
.markdown-body :deep(.mermaid-diagram svg) {
  display: block;
  max-width: 100%;
  height: auto;
  margin: 0 auto;
}
.markdown-body :deep(pre.mermaid-error) {
  border: 1px dashed #f59e0b;
}
.markdown-body :deep(.evidence-citation) {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  min-width: 19px;
  height: 18px;
  padding: 0 5px;
  margin: 0 3px;
  border-radius: 6px;
  font-size: 10px;
  line-height: 1;
  vertical-align: 3px;
  font-weight: 500;
  white-space: nowrap;
  word-break: keep-all;
  background: #eef2f8;
  color: #64748b;
  text-decoration: none;
}
.markdown-body :deep(.evidence-citation:hover) {
  background: #dbe7ff;
  color: #2563eb;
  text-decoration: none;
}
.markdown-body :deep(blockquote) {
  margin: 17px 0;
  padding: 12px 18px;
  border-left: 3px solid #dbe2ea;
  background: #f8fafc;
  color: #63748c;
}
.markdown-body :deep(code) {
  font-size: 13px;
  background: #f1f5f9;
  border-radius: 4px;
  padding: 2px 5px;
  font-family: 'IBM Plex Mono', Consolas, monospace;
}
.markdown-body :deep(pre) {
  padding: 16px;
  border-radius: 8px;
  background: #f8fafc;
  overflow-x: auto;
  margin: 16px 0;
}
.markdown-body :deep(pre code) {
  background: transparent;
  padding: 0;
  white-space: pre;
}
.markdown-body :deep(.table-scroll) {
  width: 100%;
  overflow-x: auto;
  margin: 20px 0;
}
.markdown-body :deep(table) {
  border-collapse: collapse;
  min-width: 100%;
  font-size: 13px;
}
.markdown-body :deep(th),
.markdown-body :deep(td) {
  padding: 11px 16px;
  border: 1px solid #e5e9f1;
  text-align: left;
}
.markdown-body :deep(th) {
  background: #f8fafc;
}
.markdown-body :deep(hr) {
  border: 0;
  border-top: 1px solid #e5e9f1;
  margin: 24px 0;
}
.answer-actions {
  display: flex;
  align-items: center;
  gap: 16px;
  margin-top: 17px;
}
.sources-toggle {
  display: flex;
  gap: 7px;
  align-items: center;
  padding: 7px 10px;
  background: #eef2f8;
  color: #475569;
  border-radius: 7px;
  font-size: 11px;
}
.sources-toggle:hover {
  background: #dbe7ff;
  color: #2563eb;
}
.copy-answer,
.regenerate {
  background: transparent;
  color: #929bad;
  padding: 4px 0;
  font-size: 11px;
}
.copy-answer:hover,
.regenerate:hover {
  color: #2563eb;
}
.loading-answer {
  display: flex;
  align-items: center;
  gap: 9px;
  color: #94a3b8;
  font-size: 13px;
}
.queue-status {
  display: flex;
  align-items: center;
  gap: 8px;
  color: #64748b;
  font-size: 13px;
  line-height: 1.6;
}
.queue-dot {
  width: 6px;
  height: 6px;
  flex: 0 0 6px;
  border-radius: 50%;
  background: var(--accent);
  animation: pulse 1s infinite alternate;
}
.loading-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--accent);
  animation: pulse 1s infinite alternate;
}
@keyframes pulse {
  to {
    opacity: 0.3;
  }
}
.typing-dots {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 16px;
}
.typing-dots span {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #94a3b8;
  animation: typing-bounce 1.1s infinite ease-in-out;
}
.typing-dots span:nth-child(2) {
  animation-delay: 0.15s;
}
.typing-dots span:nth-child(3) {
  animation-delay: 0.3s;
}
@keyframes typing-bounce {
  0%, 60%, 100% {
    opacity: 0.35;
    translate: 0 0;
  }
  30% {
    opacity: 1;
    translate: 0 -3px;
  }
}
.message-error {
  color: #dc2626;
  background: #fef2f2;
  padding: 12px 16px;
  border-radius: 8px;
  margin-top: 12px;
  font-size: 13px;
}
.message-status {
  color: #94a3b8;
  font-size: 12px;
  margin-top: 10px;
}
.composer-area {
  flex-shrink: 0;
  width: min(100%, 880px);
  padding: 12px 20px 20px;
  margin: 0 auto;
  background: #fff;
}
.composer {
  border: 1px solid #dbe2ea;
  border-radius: 16px;
  padding: 17px 19px 12px;
  background: #fff;
  box-shadow: 0 5px 22px #2563eb0a;
  transition:
    border-color 0.2s,
    box-shadow 0.2s;
}
.composer.focused {
  border-color: #2563eb;
  box-shadow: 0 0 0 3px #2563eb0a;
}
.composer textarea {
  display: block;
  width: 100%;
  resize: none;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--ink);
  min-height: 48px;
  max-height: 160px;
  font-size: 16px;
  line-height: 1.65;
  padding: 0;
}
.composer textarea::placeholder {
  color: #777c85;
}
.composer-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding-top: 8px;
}
.composer-mode {
  display: flex;
  gap: 7px;
  align-items: center;
  padding: 5px 9px;
  border-radius: 7px;
  background: #eaf1ff;
  color: #2563eb;
  font-size: 11px;
}
.keyboard-hint {
  font-size: 10px;
  color: #94a3b8;
  margin-left: auto;
}
.send-button.el-button {
  flex: 0 0 38px;
  width: 38px;
  height: 38px;
  margin: 0;
  padding: 0;
  border-radius: 50%;
  background: linear-gradient(140deg, #2461e9, #5955df);
  color: #fff;
  font-size: 20px;
}
.send-button.el-button:not(:disabled):hover {
  background: linear-gradient(140deg, #194fd1, #4944c5);
}
.send-button.el-button:disabled {
  background: #eef2f7;
  color: #8898ad;
  cursor: default;
}
.stop-mark {
  width: 11px;
  height: 11px;
  border-radius: 2px;
  background: currentColor;
}
.composer-meta {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 16px;
  margin-top: 11px;
  min-height: 20px;
  color: #94a3b8;
  font-size: 10px;
}
.scroll-down {
  position: absolute;
  z-index: 5;
  left: 50%;
  bottom: 208px;
  transform: translateX(-50%);
  background: #fff;
  color: #94a3b8;
  border-radius: 50%;
  width: 34px;
  height: 34px;
  padding: 0;
  box-shadow: 0 2px 10px #0f172a1a !important;
}
.workspace-body {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
}
.welcome-mode .workspace-header {
  border-bottom-color: transparent;
}
.welcome-mode .workspace-body {
  display: block;
  overflow-y: auto;
  scrollbar-gutter: stable both-edges;
  padding: clamp(30px, calc((100dvh - 650px) * 0.55), 152px) 24px 20px;
}
.welcome,
.welcome-mode .composer-area,
.welcome-suggestions {
  width: min(100%, 790px);
  margin-inline: auto;
}
.welcome {
  text-align: center;
  margin-bottom: 30px;
}
.welcome h1 {
  margin: 0;
  color: #141517;
  font-size: clamp(25px, 1.25rem + 1vw, 34px);
  font-weight: 700;
  line-height: 1.3;
}
.welcome-mode .composer-area {
  padding: 0;
  background: transparent;
}
.welcome-mode .composer {
  padding: 16px 16px 10px;
  border-color: #b4c3ef;
  border-radius: 20px;
  box-shadow: 0 6px 18px #2953a710;
}
.welcome-mode .composer.focused {
  border-color: #5c7ae3;
  box-shadow: 0 0 0 3px #566fe511;
}
.welcome-mode .composer textarea {
  min-height: 62px;
}
.welcome-mode .mode-trigger {
  min-height: 32px;
}
.welcome-suggestions {
  margin-top: 20px;
  padding: 0 6px;
}
.welcome-suggestions h2 {
  margin: 0 8px 5px;
  color: var(--muted-ink);
  font-size: 13px;
  font-weight: 400;
}
.prompt-pill {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 10px 8px;
  border-radius: 7px;
  background: transparent;
  color: var(--ink);
  font-size: 14px;
  line-height: 1.5;
  text-align: left;
  font-weight: 400;
}
.prompt-pill + .prompt-pill {
  border-top: 1px solid #eff1f5;
}
.prompt-pill svg {
  width: 15px;
  height: 15px;
  flex-shrink: 0;
  color: #657792;
}
.prompt-pill:hover {
  background: #f4f7fd;
  color: var(--accent);
}
.welcome-footer {
  flex-shrink: 0;
  padding: 6px 14px max(10px, env(safe-area-inset-bottom));
  color: #6f7b8e;
  font-size: 11px;
  text-align: center;
}
.chat-shell button:focus-visible,
.chat-shell a:focus-visible {
  outline: 2px solid #60a5fa;
  outline-offset: 3px;
}
@media (min-width: 1700px) {
  .chat-shell { --sidebar-width: 248px; }
  .messages-inner,
  .composer-area {
    width: min(94%, 880px);
  }
}
@media (max-width: 1000px) {
  .chat-shell { --sidebar-width: 208px; }
  .workspace-header {
    padding: 0 24px;
  }
  .messages-inner {
    padding-inline: 6%;
  }
  .composer-area {
    padding-inline: 6%;
  }
}
@media (max-width: 760px) {
  .sidebar-track { display: contents; }
  .sidebar {
    position: fixed;
    inset: 0 auto 0 0;
    z-index: 40;
    width: 264px;
    visibility: hidden;
    transform: translateX(-100%);
    transition: transform 220ms var(--chat-ease), visibility 0s linear 220ms;
  }
  .sidebar-collapsed .sidebar {
    transition: transform 220ms var(--chat-ease), visibility 0s linear 220ms;
  }
  .sidebar.is-open,
  .sidebar-collapsed .sidebar.is-open {
    visibility: visible;
    transform: translateX(0);
    transition-delay: 0s;
  }
  .sidebar-scrim {
    display: block;
    position: fixed;
    inset: 0 0 0 264px;
    z-index: 35;
    border: 0;
    border-radius: 0;
    background: #0f172a40;
  }
  .mobile-menu {
    display: grid;
  }
  .workspace-header {
    height: 58px;
    padding: 0 20px;
  }
  .session-title {
    max-width: 55vw;
  }
  .home-link {
    font-size: 10px;
  }
  .messages-inner {
    padding: 25px 20px 12px;
  }
  .markdown-body {
    font-size: 16px;
  }
  .user-bubble {
    max-width: 94%;
    padding: 13px 18px;
    font-size: 16px;
  }
  .composer-area {
    padding: 10px 15px max(14px, env(safe-area-inset-bottom));
  }
  .composer {
    padding: 14px 14px 10px;
    border-radius: 12px;
  }
  .keyboard-hint {
    display: none;
  }
  .send-button.el-button {
    margin-left: auto;
  }
  .welcome-mode .workspace-body {
    padding: 32px 13px 16px;
    scrollbar-gutter: auto;
  }
  .welcome {
    margin-bottom: 22px;
  }
  .welcome-mode .composer {
    padding: 13px 11px 9px;
    border-radius: 16px;
  }
  .welcome-suggestions {
    padding-inline: 0;
    margin-top: 16px;
  }
  .composer-meta {
    font-size: 9px;
    gap: 10px;
  }
  .scroll-down {
    bottom: 190px;
  }
}
@media (max-height: 620px) {
  .welcome-mode .workspace-body { padding-top: 18px; }
  .welcome { margin-bottom: 16px; }
}

.feedback-panel {
  margin-top: 12px;
  padding: 12px 14px;
  border: 1px solid #e5e9f1;
  border-radius: 12px;
  background: #f8fafc;
  max-width: 520px;
  display: grid;
  gap: 10px;
}
.feedback-choices {
  display: flex;
  gap: 8px;
}
.feedback-choice {
  padding: 6px 12px;
  border-radius: 8px;
  border: 1px solid #e2e8f0 !important;
  background: #fff;
  color: #475569;
  font-size: 12px;
}
.feedback-choice.active {
  border-color: #2563eb !important;
  background: #eaf1ff;
  color: #2563eb;
}
.feedback-input {
  width: 100%;
  border: 1px solid #dbe2ea;
  border-radius: 8px;
  padding: 8px 10px;
  font-size: 12px;
  color: #1e293b;
  background: #fff;
  outline: none;
  font-family: inherit;
}
.feedback-input:focus {
  border-color: #93b4f5;
  box-shadow: 0 0 0 3px #2563eb12;
}
.feedback-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}
.feedback-submit {
  padding: 6px 14px;
  border-radius: 8px;
  background: #2563eb;
  color: #fff;
  font-size: 12px;
}
.feedback-submit:disabled {
  background: #cbd5e1;
  cursor: default;
}
.feedback-cancel {
  padding: 6px 10px;
  background: transparent;
  color: #64748b;
  font-size: 12px;
}
.favorites-overlay {
  position: fixed;
  inset: 0;
  z-index: 200;
  background: rgb(15 23 42 / 28%);
  backdrop-filter: blur(2px);
  display: grid;
  place-items: center;
  padding: 24px;
}
.favorites-close {
  width: 30px;
  height: 30px;
  padding: 0;
  background: transparent;
  color: #64748b;
  font-size: 22px;
  line-height: 1;
  border-radius: 6px;
}
.favorites-close:hover {
  color: #1e293b;
}
.favorites-empty {
  color: #94a3b8;
  font-size: 13px;
  line-height: 1.8;
  padding: 60px 20px;
  text-align: center;
}
.selection-hint-wrap {
  display: flex;
  justify-content: center;
  margin-bottom: 18px;
}
.selection-hint-btn {
  padding: 7px 16px;
  border-radius: 999px;
  background: #f5f7fa;
  border: 1px solid #e5e9f1 !important;
  color: #475569;
  font-size: 12px;
}
.selection-hint-btn:hover {
  color: #2563eb;
  border-color: #93b4f5 !important;
  background: #eef4ff;
}
.message-row.selecting {
  position: relative;
  padding-left: 38px;
}
.msg-check {
  position: absolute;
  left: 0;
  top: 4px;
  width: 20px;
  height: 20px;
  display: grid;
  place-items: center;
  padding: 0;
  border: 1.5px solid #cbd5e1 !important;
  border-radius: 6px;
  background: #fff;
  color: #fff;
  font-size: 13px;
  line-height: 1;
  cursor: pointer;
}
.row-user.selecting .msg-check {
  top: 14px;
}
.msg-check[aria-checked='true'] {
  background: #2563eb;
  border-color: #2563eb !important;
}
.msg-check:disabled {
  opacity: 0.35;
  cursor: default;
}
.selection-bar {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 12px 24px max(16px, env(safe-area-inset-bottom));
  border-top: 1px solid #e5e9f1;
  background: #fff;
}
.selection-all {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: #475569;
  cursor: pointer;
}
.selection-all input {
  width: 16px;
  height: 16px;
  accent-color: #2563eb;
}
.selection-center {
  flex: 1;
  display: flex;
  justify-content: center;
}
.selection-save {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  padding: 6px 18px;
  border-radius: 10px;
  background: transparent;
  color: #2563eb;
  font-size: 12px;
}
.selection-save:hover:not(:disabled) {
  background: #eaf1ff;
}
.selection-save:disabled {
  color: #cbd5e1;
  cursor: default;
}
.selection-close {
  width: 32px;
  height: 32px;
  display: grid;
  place-items: center;
  padding: 0;
  border-radius: 8px;
  background: transparent;
  color: #64748b;
  font-size: 24px;
  line-height: 1;
}
.selection-close:hover {
  background: #f1f5f9;
  color: #1e293b;
}
.favorites-page {
  position: absolute;
  inset: 0;
  z-index: 25;
  background: #fff;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.favorites-page-header {
  padding: 28px 36px 0;
  display: flex;
  flex-direction: column;
  gap: 18px;
  flex-shrink: 0;
}
.favorites-page-header h1 {
  margin: 0;
  font-size: 24px;
  font-weight: 700;
  color: #0f172a;
  letter-spacing: -0.3px;
}
.favorites-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
}
.favorites-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.favorites-tabs button {
  padding: 6px 14px;
  border-radius: 8px;
  background: transparent;
  color: #64748b;
  font-size: 13px;
}
.favorites-tabs button:hover {
  color: #1e293b;
  background: #f8fafc;
}
.favorites-tabs button.active {
  background: #2563eb;
  color: #fff;
  font-weight: 500;
}
.favorites-manage-btn {
  padding: 7px 14px;
  border-radius: 8px;
  border: 1px solid #e5e9f1 !important;
  background: #fff;
  color: #475569;
  font-size: 12px;
}
.favorites-manage-btn:hover {
  border-color: #93b4f5 !important;
  color: #2563eb;
}
.favorites-page-content {
  flex: 1;
  overflow-y: auto;
  padding: 22px 36px 40px;
}
.favorites-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));
  gap: 16px;
}
.favorite-card {
  position: relative;
  border: 1px solid #e5e9f1;
  border-radius: 14px;
  padding: 18px;
  background: #fff;
  cursor: pointer;
  transition:
    border-color 0.15s,
    box-shadow 0.15s;
  min-height: 158px;
  display: flex;
  flex-direction: column;
}
.favorite-card:hover {
  border-color: #93b4f5;
  box-shadow: 0 6px 20px #2563eb12;
}
.favorite-card.selected {
  border-color: #2563eb;
  box-shadow: 0 0 0 2px #2563eb22;
}
.favorite-card-check {
  position: absolute;
  top: 14px;
  right: 14px;
  width: 20px;
  height: 20px;
  display: grid;
  place-items: center;
  padding: 0;
  border: 1.5px solid #cbd5e1 !important;
  border-radius: 6px;
  background: #fff;
  color: #fff;
  font-size: 13px;
  line-height: 1;
}
.favorite-card-check[aria-checked='true'] {
  background: #2563eb;
  border-color: #2563eb !important;
}
.favorite-card-title {
  margin: 0 0 8px;
  padding-right: 26px;
  font-size: 15px;
  font-weight: 600;
  color: #1e293b;
  line-height: 1.5;
  overflow: hidden;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}
.favorite-card-preview {
  margin: 0;
  font-size: 12.5px;
  color: #64748b;
  line-height: 1.7;
  overflow: hidden;
  display: -webkit-box;
  -webkit-line-clamp: 4;
  -webkit-box-orient: vertical;
}
.favorite-card-meta {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  margin-top: auto;
  padding-top: 12px;
  font-size: 11px;
  color: #94a3b8;
}
.favorites-manage-bar {
  flex-shrink: 0;
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 12px 36px;
  border-top: 1px solid #e5e9f1;
  background: #fff;
}
.favorites-delete-selected {
  padding: 8px 16px;
  border-radius: 8px;
  background: #dc2626;
  color: #fff;
  font-size: 13px;
}
.favorites-delete-selected:disabled {
  background: #e2e8f0;
  color: #94a3b8;
  cursor: default;
}
.favorite-detail-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  padding: 18px 28px;
  flex-shrink: 0;
}
.favorite-back {
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  padding: 0;
  border-radius: 8px;
  background: transparent;
  color: #1e293b;
  font-size: 20px;
}
.favorite-back:hover {
  background: #f1f5f9;
}
.favorite-detail-actions {
  display: flex;
  gap: 10px;
}
.favorite-action-btn {
  padding: 8px 14px;
  border-radius: 9px;
  border: 1px solid #e5e9f1 !important;
  background: #fff;
  color: #334155;
  font-size: 12px;
}
.favorite-action-btn:hover:not(:disabled) {
  border-color: #93b4f5 !important;
  color: #2563eb;
}
.favorite-action-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}
.favorite-action-btn.danger {
  color: #dc2626;
}
.favorite-action-btn.danger:hover {
  border-color: #fca5a5 !important;
  background: #fef2f2;
  color: #dc2626;
}
.favorite-detail-body {
  flex: 1;
  overflow-y: auto;
  padding: 8px 36px 48px;
  width: 100%;
  max-width: 960px;
  margin: 0 auto;
}
.favorite-detail-heading h1 {
  margin: 0;
  font-size: 24px;
  font-weight: 700;
  color: #0f172a;
  line-height: 1.4;
}
.favorite-detail-title-row {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}
.favorite-rename-btn {
  flex-shrink: 0;
  margin-top: 4px;
  padding: 5px 10px;
  border-radius: 7px;
  border: 1px solid #e5e9f1 !important;
  background: #fff;
  color: #64748b;
  font-size: 11px;
}
.favorite-rename-btn:hover {
  color: #2563eb;
  border-color: #93b4f5 !important;
}
.favorite-rename-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
  max-width: 520px;
}
.favorite-rename-row input {
  flex: 1;
  border: 1px solid #dbe2ea;
  border-radius: 8px;
  padding: 8px 10px;
  font-size: 13px;
  font-family: inherit;
  color: #1e293b;
  outline: none;
}
.favorite-rename-row input:focus {
  border-color: #93b4f5;
  box-shadow: 0 0 0 3px #2563eb12;
}
.favorite-rename-save {
  padding: 8px 14px;
  border-radius: 8px;
  background: #2563eb;
  color: #fff;
  font-size: 12px;
}
.favorite-rename-save:disabled {
  background: #cbd5e1;
  cursor: default;
}
.favorite-rename-cancel {
  padding: 8px 10px;
  border-radius: 8px;
  background: transparent;
  color: #64748b;
  font-size: 12px;
}
.favorite-detail-date {
  margin: 8px 0 0;
  font-size: 12px;
  color: #94a3b8;
}
.favorite-detail-notice {
  margin: 10px 0 0;
  padding: 8px 12px;
  border-radius: 8px;
  background: #fef2f2;
  color: #dc2626;
  font-size: 12px;
  line-height: 1.6;
}
.favorite-detail-messages {
  margin-top: 28px;
}
.favorite-save-dialog {
  width: min(420px, 100%);
  position: relative;
  background: #fff;
  border-radius: 18px;
  padding: 26px 24px 22px;
  box-shadow: 0 20px 60px #0f172a22;
  display: grid;
  gap: 12px;
}
.favorite-save-dialog h2 {
  margin: 0;
  font-size: 18px;
  color: #1e293b;
}
.favorite-save-dialog p {
  margin: 0;
  font-size: 12px;
  color: #64748b;
  line-height: 1.6;
}
.favorite-save-close {
  position: absolute;
  top: 12px;
  right: 12px;
}
.favorite-save-actions {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  margin-top: 4px;
}
.favorite-save-actions .dialog-secondary,
.favorite-save-actions .dialog-primary {
  width: auto;
  margin-top: 0;
  padding: 9px 16px;
  font-size: 13px;
}
.favorite-toast {
  position: fixed;
  left: 50%;
  bottom: 32px;
  transform: translateX(-50%);
  z-index: 300;
  padding: 10px 18px;
  border-radius: 999px;
  background: #1e293b;
  color: #fff;
  font-size: 12px;
  box-shadow: 0 8px 24px #0f172a2a;
}
@media (max-width: 760px) {
  .selection-bar {
    padding-inline: 16px;
  }
  .favorites-page-header {
    padding: 22px 18px 0;
  }
  .favorites-page-content {
    padding: 18px 18px 30px;
  }
  .favorites-manage-bar {
    padding: 12px 18px;
  }
  .favorite-detail-top {
    padding: 14px 16px;
  }
  .favorite-detail-body {
    padding: 8px 18px 36px;
  }
  .favorite-detail-heading h1 {
    font-size: 20px;
  }
  .favorites-grid {
    grid-template-columns: 1fr;
  }
}

/* 交互反馈与页面切换 */
.chat-shell :is(.toggle-sidebar, .mobile-menu, .new-chat, .history-item, .feature-nav button,
  .prompt-pill, .mode-trigger,
  .writing-chip-label, .writing-chip-close, .answer-actions button),
.chat-shell a,
.dialog-primary,
.dialog-secondary,
.dialog-close,
.dialog-switch {
  transition: background-color 140ms ease, color 140ms ease, border-color 140ms ease;
}
.chat-shell button:not(:disabled):active,
.dialog-primary:not(:disabled):active,
.dialog-secondary:active {
  scale: 0.98;
}
.send-button {
  transition: background-color 140ms ease, color 140ms ease, scale 140ms ease;
}
.chat-content-enter {
  animation: chat-content-in 180ms cubic-bezier(0.22, 1, 0.36, 1) both;
}
.welcome h1 .chat-content-enter {
  display: inline-block;
}
@keyframes chat-content-in {
  from { opacity: 0; translate: 0 4px; }
  to { opacity: 1; translate: 0 0; }
}
.chat-fade-enter-active,
.chat-fade-leave-active,
.chat-dialog-enter-active,
.chat-dialog-leave-active,
.chat-screen-enter-active,
.chat-screen-leave-active {
  transition: opacity 160ms ease;
}
.chat-pop-enter-active,
.chat-pop-leave-active {
  transition: opacity 150ms ease, translate 170ms cubic-bezier(0.22, 1, 0.36, 1);
}
.chat-dialog-enter-active :is(.login-dialog, .favorite-save-dialog),
.chat-dialog-leave-active :is(.login-dialog, .favorite-save-dialog) {
  transition: translate 160ms cubic-bezier(0.22, 1, 0.36, 1);
}
.chat-fade-enter-from,
.chat-fade-leave-to,
.chat-pop-enter-from,
.chat-pop-leave-to,
.chat-dialog-enter-from,
.chat-dialog-leave-to,
.chat-screen-enter-from,
.chat-screen-leave-to {
  opacity: 0;
}
.chat-pop-enter-from,
.chat-pop-leave-to,
.chat-dialog-enter-from :is(.login-dialog, .favorite-save-dialog),
.chat-dialog-leave-to :is(.login-dialog, .favorite-save-dialog) {
  translate: 0 5px;
}
.chat-pop-leave-active,
.chat-dialog-leave-active,
.chat-screen-leave-active,
.chat-fade-leave-active {
  pointer-events: none;
}
.writing-types-reveal {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  grid-template-rows: 1fr;
}
.writing-types-clip {
  min-width: 0;
  min-height: 0;
}
.chat-expand-enter-active,
.chat-expand-leave-active {
  transition: grid-template-rows 180ms var(--chat-ease), opacity 150ms ease;
}
.chat-expand-enter-active .writing-types-clip,
.chat-expand-leave-active .writing-types-clip {
  overflow: clip;
}
.chat-expand-leave-active {
  pointer-events: none;
}
.chat-expand-enter-from,
.chat-expand-leave-to {
  grid-template-rows: 0fr;
  opacity: 0;
}
@media (prefers-reduced-motion: reduce) {
  .sidebar-collapsed .sidebar,
  .sidebar {
    transition-delay: 0ms;
  }
  .chat-shell button:not(:disabled):active,
  .dialog-primary:not(:disabled):active,
  .dialog-secondary:active {
    scale: none;
  }
}
</style>

<style scoped>
.markdown-body :deep(.evidence-citation) {
  background: #eef2f8;
  color: #64748b;
  font-weight: 400;
  white-space: nowrap;
}
.markdown-body :deep(.evidence-citation:hover) {
  background: #dbe7ff;
  color: #2563eb;
}

.account-area {
  position: relative;
  display: flex;
  align-items: center;
  gap: 4px;
}
.account-card {
  flex: 1;
  min-width: 0;
  min-height: 40px;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 7px;
  border-radius: 8px;
  color: #202c3e;
  text-align: left;
  transition: background-color 150ms ease;
}
.account-card:hover,
.account-card[aria-expanded="true"] {
  background: #eaf0f9;
}
.account-avatar {
  width: 25px;
  height: 25px;
  flex: none;
  border-radius: 50%;
  object-fit: cover;
  background: #eaf1ff;
}
.guest-avatar {
  display: grid;
  place-items: center;
  background: #a7afbe;
  color: #fff;
  font-size: 17px;
}
.account-name-label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  font-size: 14px;
  font-weight: 600;
}
.account-chevron {
  flex: none;
  color: #68778e;
  font-size: 13px;
}
.account-menu {
  position: absolute;
  left: 0;
  right: 0;
  bottom: calc(100% + 8px);
  z-index: 45;
  display: grid;
  gap: 2px;
  padding: 8px;
  border-radius: 14px;
  border: 1px solid #e5e9f1;
  background: #fff;
  box-shadow: 0 12px 30px #0f172a1a;
}
.account-menu button,
.account-menu a {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 10px 12px;
  border-radius: 10px;
  background: transparent;
  color: #334155;
  font-size: 14px;
  font-weight: 400;
  text-align: left;
  text-decoration: none;
}
.account-menu button .el-icon,
.account-menu a .el-icon {
  font-size: 16px;
  color: #64748b;
}
.account-menu button:hover,
.account-menu a:hover {
  background: #f3f6fb;
  color: #2563eb;
}
.account-menu button:hover .el-icon,
.account-menu a:hover .el-icon {
  color: #2563eb;
}
.account-menu button.danger {
  color: #dc2626;
}
.account-menu button.danger:hover {
  background: #fef2f2;
  color: #dc2626;
}
.account-menu button.danger:hover .el-icon {
  color: #dc2626;
}
.account-menu-divider {
  height: 1px;
  background: #eef2f7;
  margin: 5px 0;
}
.profile-content {
  flex: 1;
  overflow-y: auto;
  scrollbar-width: none;
  padding: 4px 24px 48px;
  width: 100%;
  max-width: 720px;
  margin: 0 auto;
}
.profile-content::-webkit-scrollbar {
  display: none;
}
.profile-title {
  margin: 0 0 20px;
  text-align: center;
  font-size: 22px;
  font-weight: 700;
  color: #0f172a;
}
.profile-avatar-wrap {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  margin-bottom: 28px;
}
.profile-avatar {
  width: 96px;
  height: 96px;
  border-radius: 50%;
  object-fit: cover;
  border: 1px solid #e5e9f1;
  background: #eaf1ff;
  box-shadow: 0 6px 18px #2563eb18;
}
.profile-avatar-btn {
  padding: 6px 14px;
  border-radius: 999px;
  background: #eaf1ff;
  color: #2563eb;
  font-size: 13px;
}
.profile-avatar-btn:hover:not(:disabled) {
  background: #dfe9ff;
}
.profile-avatar-btn:disabled {
  opacity: 0.6;
  cursor: default;
}
.profile-file-input {
  display: none;
}
.profile-avatar-hint {
  margin: 0;
  font-size: 12px;
  color: #94a3b8;
}
.profile-form {
  display: grid;
  gap: 12px;
}
.profile-row {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 10px 16px;
  min-height: 48px;
  border: 1px solid #e5e9f1;
  border-radius: 10px;
  background: #f5f7fa;
}
.profile-label {
  width: 76px;
  flex-shrink: 0;
  font-size: 14px;
  font-weight: 600;
  color: #1e293b;
}
.profile-row-edit {
  cursor: text;
  transition: border-color 140ms ease, background-color 140ms ease, box-shadow 140ms ease;
}
.profile-row-edit:focus-within {
  border-color: #93b4f5;
  background: #fff;
  box-shadow: 0 0 0 3px #2563eb14;
}
.profile-input {
  flex: 1;
  min-width: 0;
  padding: 4px 0;
  border: 0;
  outline: 0;
  background: transparent;
  font-size: 14px;
  color: #1e293b;
  font-family: inherit;
}
.profile-input::placeholder {
  color: #94a3b8;
}
.profile-row-icon {
  flex: none;
  color: #94a3b8;
  font-size: 14px;
}
.profile-row-edit:focus-within .profile-row-icon {
  color: #2563eb;
}
.profile-role {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 12px;
  border-radius: 999px;
  background: #eef2f7;
  color: #475569;
  font-size: 13px;
  font-weight: 600;
  line-height: 1.6;
}
.profile-role-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #94a3b8;
}
.profile-role.admin {
  background: #eaf1ff;
  color: #265bdc;
}
.profile-role.admin .profile-role-dot {
  background: #2563eb;
}
.profile-role-note {
  flex: 1;
  min-width: 0;
  text-align: right;
  font-size: 12px;
  color: #94a3b8;
}
.profile-row-select {
  position: relative;
  cursor: pointer;
  transition: border-color 140ms ease, background-color 140ms ease, box-shadow 140ms ease;
}
.profile-row-select.open {
  border-color: #93b4f5;
  background: #fff;
  box-shadow: 0 0 0 3px #2563eb14;
}
.profile-select-trigger {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 4px 0;
  border-radius: 6px;
  background: transparent;
  color: #1e293b;
  font-size: 14px;
  text-align: left;
}
.profile-select-caret {
  flex: none;
  color: #64748b;
  font-size: 13px;
  transition: rotate 160ms ease, color 140ms ease;
}
.profile-select-caret.open {
  rotate: 180deg;
  color: #2563eb;
}
.profile-select-menu {
  position: absolute;
  top: calc(100% + 6px);
  left: 0;
  right: 0;
  z-index: 30;
  display: grid;
  gap: 2px;
  margin: 0;
  padding: 6px;
  list-style: none;
  border: 1px solid #e5e9f1;
  border-radius: 12px;
  background: #fff;
  box-shadow: 0 14px 34px #0f172a1f;
  outline: none;
}
.profile-select-menu li {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 9px 12px;
  border-radius: 8px;
  color: #334155;
  font-size: 14px;
  cursor: pointer;
  transition: background-color 120ms ease, color 120ms ease;
}
.profile-select-menu li .el-icon {
  font-size: 15px;
}
.profile-select-menu li.active {
  background: #f3f6fb;
}
.profile-select-menu li.selected {
  color: #2563eb;
  font-weight: 600;
}
.profile-select-menu li.selected.active {
  background: #eef4ff;
}
.profile-save {
  width: 100%;
  padding: 12px;
  border-radius: 10px;
  background: #2563eb;
  color: #fff;
  font-size: 14px;
  font-weight: 500;
}
.profile-save:hover:not(:disabled) {
  background: #1d4ed8;
}
.profile-save:disabled {
  background: #cbd5e1;
  cursor: default;
}
.profile-notice {
  margin: 0;
  font-size: 13px;
  color: #16a34a;
}
@media (max-width: 760px) {
  .profile-content {
    padding: 4px 18px 36px;
  }
  .profile-row {
    padding: 10px 12px;
    gap: 10px;
  }
  .profile-label {
    width: 68px;
  }
}

/* 账号登录 / 注册弹框 */
.auth-overlay {
  z-index: 260;
}
.auth-dialog {
  width: min(860px, 100%);
  max-height: calc(100dvh - 32px);
  display: grid;
  grid-template-columns: 360px minmax(0, 1fr);
  overflow: hidden;
  border-radius: 24px;
  background: #fff;
  box-shadow: 0 30px 90px #0f172a3d;
  font-family: var(--policy-chat-font);
}
.auth-aside {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 28px;
  overflow: hidden;
  padding: 34px 30px 30px;
  background: linear-gradient(158deg, #16295f 0%, #2149b8 52%, #2f6fe4 100%);
  color: #fff;
}
.auth-aside::before {
  content: '';
  position: absolute;
  inset: 0;
  background-image: radial-gradient(rgb(255 255 255 / 16%) 1px, transparent 1px);
  background-size: 18px 18px;
  mask-image: linear-gradient(180deg, rgb(0 0 0 / 85%), transparent 72%);
  pointer-events: none;
}
.auth-aside::after {
  content: '';
  position: absolute;
  right: -90px;
  bottom: -110px;
  width: 260px;
  height: 260px;
  border-radius: 50%;
  background: radial-gradient(circle, rgb(125 211 252 / 45%), transparent 68%);
  pointer-events: none;
}
.auth-aside-brand {
  position: relative;
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 18px;
  font-weight: 700;
  letter-spacing: 0.02em;
}
.auth-aside-brand img {
  width: 34px;
  height: 34px;
  padding: 5px;
  border-radius: 10px;
  background: rgb(255 255 255 / 92%);
  box-sizing: border-box;
}
.auth-aside-copy {
  position: relative;
  margin-top: 12px;
}
.auth-aside-copy h3 {
  margin: 0 0 12px;
  font-size: 26px;
  font-weight: 700;
  line-height: 1.42;
  letter-spacing: 0.01em;
}
.auth-aside-copy p {
  margin: 0;
  font-size: 13px;
  line-height: 1.8;
  color: rgb(255 255 255 / 76%);
}
.auth-aside-points {
  position: relative;
  display: grid;
  gap: 14px;
  margin: auto 0 0;
  padding: 0;
  list-style: none;
}
.auth-aside-points li {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
  color: rgb(255 255 255 / 88%);
}
.auth-aside-points .el-icon {
  flex: none;
  width: 28px;
  height: 28px;
  border-radius: 9px;
  background: rgb(255 255 255 / 14%);
  font-size: 14px;
}
.auth-main {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: center;
  padding: 44px 42px 36px;
}
.auth-close {
  position: absolute;
  top: 16px;
  right: 16px;
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  padding: 0;
  border-radius: 10px;
  background: transparent;
  color: #64748b;
  font-size: 16px;
}
.auth-close:hover:not(:disabled) {
  background: #f1f5f9;
  color: #1e293b;
}
.auth-heading {
  display: grid;
  gap: 8px;
  margin-bottom: 24px;
}
.auth-eyebrow {
  justify-self: start;
  padding: 3px 10px;
  border-radius: 999px;
  background: #eef4ff;
  color: #265bdc;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.06em;
}
.auth-heading h2 {
  margin: 2px 0 0;
  color: #0f172a;
  font-size: 26px;
  font-weight: 700;
  line-height: 1.35;
}
.auth-description {
  margin: 0;
  color: #64748b;
  font-size: 14px;
  line-height: 1.7;
}
.auth-form {
  display: grid;
  gap: 16px;
}
.auth-field {
  display: grid;
  gap: 7px;
}
.auth-label {
  color: #334155;
  font-size: 13px;
  font-weight: 600;
}
.auth-input-wrap {
  position: relative;
  display: flex;
  align-items: center;
  height: 48px;
  border: 1px solid #dbe2ea;
  border-radius: 12px;
  background: #f8fafc;
  transition: border-color 140ms ease, background-color 140ms ease, box-shadow 140ms ease;
}
.auth-input-wrap:focus-within {
  border-color: #2563eb;
  background: #fff;
  box-shadow: 0 0 0 4px #2563eb1a;
}
.auth-input-icon {
  position: absolute;
  left: 14px;
  color: #94a3b8;
  font-size: 16px;
  pointer-events: none;
}
.auth-input-wrap:focus-within .auth-input-icon {
  color: #2563eb;
}
.auth-input {
  width: 100%;
  height: 100%;
  padding: 0 14px 0 42px;
  border: 0;
  outline: 0;
  background: transparent;
  color: #0f172a;
  font-size: 15px;
  font-family: inherit;
}
.auth-input-password {
  padding-right: 46px;
}
.auth-input::placeholder {
  color: #94a3b8;
}
.auth-input:-webkit-autofill {
  -webkit-box-shadow: 0 0 0 100px #f8fafc inset;
}
.auth-eye {
  position: absolute;
  right: 7px;
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  padding: 0;
  border-radius: 9px;
  background: transparent;
  color: #64748b;
  font-size: 16px;
}
.auth-eye:hover {
  background: #eef2f7;
  color: #1e293b;
}
.auth-error {
  margin: 0;
  padding: 9px 12px;
  border: 1px solid #fecaca;
  border-radius: 10px;
  background: #fef2f2;
  color: #b42336;
  font-size: 13px;
  line-height: 1.6;
}
.auth-submit {
  display: grid;
  place-items: center;
  width: 100%;
  height: 48px;
  margin-top: 4px;
  padding: 0 16px;
  border-radius: 12px;
  background: linear-gradient(135deg, #2f6fe4 0%, #2250c8 100%);
  color: #fff;
  font-size: 15px;
  font-weight: 600;
  letter-spacing: 0.02em;
  box-shadow: 0 10px 22px #2563eb3d;
  transition: filter 140ms ease, box-shadow 140ms ease, background-color 140ms ease;
}
.auth-submit:hover:not(:disabled) {
  filter: brightness(1.05);
  box-shadow: 0 12px 26px #2563eb4d;
}
.auth-submit:disabled {
  background: #93b4f5;
  box-shadow: none;
  cursor: default;
}
.auth-actions {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  margin-top: 18px;
  font-size: 13px;
}
.auth-switch-label {
  color: #64748b;
}
.auth-switch {
  padding: 2px 4px;
  border-radius: 6px;
  background: transparent;
  color: #2563eb;
  font-size: 13px;
  font-weight: 600;
}
.auth-switch:focus,
.auth-switch:focus-visible {
  outline: none;
}
.auth-switch:hover:not(:disabled),
.auth-switch:focus-visible:not(:disabled) {
  text-decoration: underline;
  text-underline-offset: 4px;
}
.auth-divider {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 18px 0 14px;
  color: #94a3b8;
  font-size: 12px;
  line-height: 1;
}
.auth-divider::before,
.auth-divider::after {
  content: '';
  flex: 1;
  height: 1px;
  background: #e5e9f1;
}
.auth-guest {
  width: 100%;
  height: 44px;
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  background: #fff;
  color: #475569;
  font-size: 14px;
  transition: border-color 140ms ease, color 140ms ease, background-color 140ms ease;
}
.auth-guest:hover:not(:disabled) {
  border-color: #93b4f5;
  background: #f5f9ff;
  color: #2563eb;
}

/* 退出登录确认 */
.confirm-dialog {
  position: relative;
  display: grid;
  gap: 8px;
  width: min(400px, 100%);
  padding: 26px 24px 22px;
  border-radius: 18px;
  background: #fff;
  box-shadow: 0 20px 60px #0f172a22;
  font-family: var(--policy-chat-font);
}
.confirm-dialog h2 {
  margin: 0;
  color: #1e293b;
  font-size: 18px;
  font-weight: 700;
}
.confirm-dialog p {
  margin: 0;
  color: #64748b;
  font-size: 14px;
  line-height: 1.7;
}
.confirm-dialog-close {
  position: absolute;
  top: 10px;
  right: 10px;
}
.confirm-dialog-actions {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  margin-top: 14px;
}
.confirm-dialog-actions .dialog-secondary,
.confirm-dialog-actions .dialog-primary {
  width: auto;
  margin-top: 0;
  padding: 9px 22px;
  border-radius: 10px;
  font-size: 14px;
  font-weight: 500;
}
.confirm-dialog-actions .dialog-secondary {
  border: 1px solid #cbd5e1;
  background: #fff;
  color: #334155;
}
.confirm-dialog-actions .dialog-secondary:hover {
  border-color: #93b4f5;
  background: #f5f9ff;
  color: #2563eb;
}

.chat-dialog-enter-active .auth-dialog,
.chat-dialog-leave-active .auth-dialog,
.chat-dialog-enter-active .confirm-dialog,
.chat-dialog-leave-active .confirm-dialog {
  transition: translate 160ms cubic-bezier(0.22, 1, 0.36, 1), scale 160ms cubic-bezier(0.22, 1, 0.36, 1);
}
.chat-dialog-enter-from .auth-dialog,
.chat-dialog-leave-to .auth-dialog,
.chat-dialog-enter-from .confirm-dialog,
.chat-dialog-leave-to .confirm-dialog {
  translate: 0 8px;
  scale: 0.98;
}

@media (max-width: 760px) {
  .auth-dialog {
    grid-template-columns: 1fr;
    max-height: calc(100dvh - 24px);
    overflow-y: auto;
  }
  .auth-aside {
    gap: 12px;
    padding: 20px 22px 18px;
  }
  .auth-aside-copy {
    margin-top: 0;
  }
  .auth-aside-copy h3 {
    margin: 0;
    font-size: 19px;
  }
  .auth-aside-copy p,
  .auth-aside-points {
    display: none;
  }
  .auth-main {
    padding: 26px 22px 24px;
  }
  .auth-heading {
    padding-right: 30px;
  }
  .auth-heading h2 {
    font-size: 22px;
  }
}

.shell-content-main {
  flex: 1;
  min-width: 0;
  min-height: 0;
  height: 100dvh;
  overflow-y: auto;
  background: #fff;
}
.feature-nav button.active {
  background: #eaf1ff;
  color: #2563eb;
  font-weight: 600;
}

/* 检索范围展示与调整（「在此库提问」进入后默认只选当前库） */
.composer-scope {
  position: relative;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 0 4px 8px;
  font-size: 12px;
  color: #475569;
}
.scope-label { color: #64748b; font-weight: 600; }
.scope-default { color: #64748b; }
.scope-pending { display: inline-flex; align-items: center; padding: 2px 8px; border-radius: 999px; background: #fff7ed; color: #c2410c; font-size: 11.5px; font-weight: 600; white-space: nowrap; }
.scope-confirm-btn { font-weight: 700; color: #1d4ed8; }
.scope-popover-foot { gap: 12px; }
.scope-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 220px;
  padding: 2px 4px 2px 8px;
  border-radius: 999px;
  background: #eaf1ff;
  color: #2563eb;
  font-size: 12px;
}
.scope-pill.invalid { background: #fef2f2; color: #b91c1c; }
.scope-pill-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.scope-pill-x {
  border: none;
  background: transparent;
  color: inherit;
  width: 16px;
  height: 16px;
  line-height: 1;
  padding: 0;
  border-radius: 50%;
  cursor: pointer;
  font-size: 13px;
}
.scope-pill-x:hover { background: rgba(37, 99, 235, 0.12); }
.scope-adjust {
  border: 1px solid #dbe7ff;
  background: #fff;
  color: #2563eb;
  border-radius: 999px;
  padding: 2px 9px;
  font-size: 12px;
  cursor: pointer;
}
.scope-adjust:hover { background: #f5f8ff; }
.scope-link { border: none; background: transparent; color: #2563eb; font-size: 12px; padding: 0; cursor: pointer; }
.scope-alert {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin: 0 4px 8px;
  padding: 7px 10px;
  border: 1px solid #fecaca;
  border-radius: 8px;
  background: #fef2f2;
  color: #b91c1c;
  font-size: 12px;
  line-height: 1.5;
}
.scope-popover {
  position: absolute;
  left: 0;
  bottom: calc(100% + 6px);
  z-index: 40;
  width: min(340px, calc(100vw - 32px));
  max-height: min(340px, 56vh);
  overflow-y: auto;
  background: #fff;
  border: 1px solid #dbe2ea;
  border-radius: 12px;
  box-shadow: 0 16px 44px rgba(15, 23, 42, 0.18);
  padding: 10px 12px;
  color: #1e293b;
}
.scope-popover-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 4px; }
.scope-popover-head strong { font-size: 13px; }
.scope-popover-hint { margin: 0 0 6px; font-size: 11px; color: #64748b; line-height: 1.5; }
.scope-empty { padding: 8px 2px; font-size: 12px; color: #64748b; display: flex; align-items: center; gap: 8px; }
.scope-popover-list { display: flex; flex-direction: column; gap: 2px; }
.scope-group-label { margin: 6px 2px 2px; font-size: 11px; font-weight: 600; color: #94a3b8; }
.scope-option {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  border: none;
  background: transparent;
  border-radius: 7px;
  padding: 6px 7px;
  font-size: 12.5px;
  color: #334155;
  text-align: left;
  cursor: pointer;
}
.scope-option:hover { background: #f1f5f9; }
.scope-option.on { background: #eaf1ff; color: #2563eb; font-weight: 600; }
.scope-option-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.scope-option-role { font-size: 10px; color: #64748b; background: #f1f5f9; border-radius: 4px; padding: 1px 4px; }
.scope-option-mark { width: 14px; text-align: center; color: #2563eb; font-weight: 700; }
.scope-popover-foot { margin-top: 8px; padding-top: 8px; border-top: 1px solid #eef2f7; display: flex; justify-content: flex-end; }

/* 全局侧边栏右边界可拖拽：悬停高亮分割线并显示手柄 */
.chat-shell { position: relative; }
.sidebar-resizer {
  position: absolute; top: 0; bottom: 0; left: var(--sidebar-width); width: 10px;
  transform: translateX(-50%); z-index: 30; cursor: col-resize; touch-action: none; outline: none;
}
.sidebar-resizer::before {
  content: ''; position: absolute; top: 0; bottom: 0; left: 50%; width: 2px;
  transform: translateX(-50%); background: transparent; transition: background 0.15s;
}
.sidebar-resizer::after {
  content: ''; position: absolute; top: 50%; left: 50%; width: 4px; height: 34px;
  transform: translate(-50%, -50%); border-radius: 999px; background: #cbd5e1;
  opacity: 0; transition: opacity 0.15s, background 0.15s;
}
.sidebar-resizer:hover::before, .sidebar-resizer:focus-visible::before, .sidebar-resizer.dragging::before { background: #93c5fd; }
.sidebar-resizer:hover::after, .sidebar-resizer:focus-visible::after, .sidebar-resizer.dragging::after { opacity: 1; background: #60a5fa; }
@media (max-width: 760px) {
  .sidebar-resizer { display: none; }
}
</style>
