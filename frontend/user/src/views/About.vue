<template>
  <div class="about-page">
    <header class="site-header">
      <div class="header-inner">
        <router-link to="/" class="brand">
          <img class="brand-logo" src="/logo.svg" alt="政策通" />
          <span class="brand-name">政策通</span>
        </router-link>
        <nav class="site-nav">
          <router-link to="/docs" class="nav-link">文档</router-link>
          <router-link to="/kbs" class="nav-link">知识库</router-link>
          <router-link to="/about" class="nav-link active">关于</router-link>
          <button class="nav-start-btn" @click="$router.push('/')">
            立即开始
          </button>
        </nav>
      </div>
    </header>

    <section class="about-hero">
      <div class="hero-badge">
        <span class="hero-dot"></span>
        <span>关于我们</span>
      </div>
      <h1 class="hero-title">让每个人都能读懂政策</h1>
      <p class="hero-subtitle">
        政策通基于已入库政策资料与公开官方来源提供问答与深度查证，直接解释申请条件、办理材料、政策变化和办理渠道，回答附有原文引用、发布日期与官网链接。
      </p>
    </section>

    <section class="about-section">
      <div class="section-container">
        <div class="mission-grid">
          <div class="mission-card">
            <div class="mission-icon">
              <svg
                width="22"
                height="22"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="2"
              >
                <path d="M2 3h6a4 4 0 0 1 4 4v14a3 3 0 0 0-3-3H2z" />
                <path d="M22 3h-6a4 4 0 0 0-4 4v14a3 3 0 0 1 3-3h7z" />
              </svg>
            </div>
            <h3>消除信息壁垒</h3>
            <p>
              政策文件专业术语多、条文复杂。我们用 AI 把晦涩的政策语言整理成容易理解的回答，并标明原文依据。
            </p>
          </div>
          <div class="mission-card">
            <div class="mission-icon">
              <svg
                width="22"
                height="22"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="2"
              >
                <circle cx="11" cy="11" r="8" />
                <line x1="21" y1="21" x2="16.65" y2="16.65" />
              </svg>
            </div>
            <h3>精准检索</h3>
            <p>
              基于 RAG（检索增强生成）技术，从已入库政策资料中检索相关片段，回答可点击引用查看原文摘录和官网链接。
            </p>
          </div>
          <div class="mission-card">
            <div class="mission-icon">
              <svg
                width="22"
                height="22"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="2"
              >
                <polyline points="22 12 18 12 15 21 9 3 6 12 2 12" />
              </svg>
            </div>
            <h3>实时响应</h3>
            <p>
              基于 SSE 流式传输技术，回答内容会逐步显示，支持随时停止并保留已收到的内容。
            </p>
          </div>
        </div>
      </div>
    </section>

    <section class="about-section section-alt">
      <div class="section-container">
        <h2 class="section-heading">技术架构</h2>
        <p class="section-sub">
          围绕“检索依据、生成回答、保留出处”组织前后端能力。
        </p>
        <div class="tech-grid">
          <div v-for="(tech, i) in techStack" :key="tech.name" class="tech-card">
            <div class="tech-icon">{{ String(i + 1).padStart(2, '0') }}</div>
            <h4>{{ tech.name }}</h4>
            <p>{{ tech.desc }}</p>
          </div>
        </div>
      </div>
    </section>

    <section class="about-section">
      <div class="section-container">
        <h2 class="section-heading">数据来源</h2>
        <p class="section-sub">
          当前为开发版本：已接入海淀区灵活就业社会保险补贴的政策和解读，资料覆盖仍在建设。
        </p>
        <div class="source-list">
          <div class="source-item">
            <div class="source-dot"></div>
            <div>
              <h4>已入库：海淀区灵活就业社保补贴</h4>
              <p>
                政策正文和政策解读已完成解析并发布到向量库，支持检索、带引用回答和原文查看。
              </p>
            </div>
          </div>
          <div class="source-item">
            <div class="source-dot"></div>
            <div>
              <h4>附件与图解</h4>
              <p>
                相关 PDF 附件和图解尚未解析进入知识库，暂不能据此回答细节。
              </p>
            </div>
          </div>
          <div class="source-item">
            <div class="source-dot"></div>
            <div>
              <h4>计划覆盖的事项</h4>
              <p>
                就业补贴、社保和企业开办等方向会按需逐步补充，暂不承诺全面覆盖。
              </p>
            </div>
          </div>
          <div class="source-item">
            <div class="source-dot"></div>
            <div>
              <h4>查证与原文引用</h4>
              <p>
                回答中的引用编号可打开政策原文面板，查看原文摘录、发布日期和官方网页链接。
              </p>
            </div>
          </div>
        </div>
      </div>
    </section>

    <section class="about-section section-alt">
      <div class="section-container">
        <h2 class="section-heading">免责声明</h2>
        <div class="disclaimer-card">
          <div class="disclaimer-icon">
            <svg
              width="20"
              height="20"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2"
            >
              <path d="M10.29 3.86L1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71-3L13.71 3.86a2 2 0 0 0-3.42 0z" />
              <line x1="12" y1="9" x2="12" y2="13" />
              <line x1="12" y1="17" x2="12.01" y2="17" />
            </svg>
          </div>
          <div class="disclaimer-body">
            <p>
              政策通提供的所有政策解读和分析内容仅供参考，不构成任何法律建议。政策内容可能随时间变化，具体办理业务时请以政府部门最新官方文件为准。
            </p>
            <p>
              AI 生成的内容可能存在偏差，我们建议对关键政策信息进行二次核实。如因使用本平台内容产生任何决策，用户需自行承担相关责任。
            </p>
          </div>
        </div>
      </div>
    </section>

    <footer class="site-footer">
      © 2026 政策通 · AI 政策咨询平台 · 仅供参考，具体以官方文件为准
    </footer>
  </div>
</template>

<script setup>
import { useHead } from '@vueuse/head'

useHead({
  title: '关于 - 政策通',
  meta: [
    {
      name: 'description',
      content: '了解政策通：AI 驱动的政策咨询平台，让每个人都能读懂政策'
    }
  ]
})

const techStack = [
  {
    name: '大语言模型',
    desc: '负责理解问题、检索改写和生成带引用的政策回答。'
  },
  {
    name: 'RAG 检索增强',
    desc: '从已入库政策资料中检索原文片段，回答正文附带引用编号。'
  },
  {
    name: 'AI Agent 深度分析',
    desc: '登录后可用，按证据缺口多轮查证知识库与公开官方资料并分步整理，过程可展开查看。'
  },
  {
    name: 'SSE 流式推送',
    desc: '回答逐步返回，支持停止生成并保留已收到内容。'
  },
  {
    name: '向量知识库',
    desc: '政策文档结构化入库与分块检索，保留原件与版本信息。'
  },
  {
    name: '游客与账号会话',
    desc: '游客问答免登录、临时对话刷新清空；登录账号可使用深度分析。'
  }
]
</script>

<style scoped>
.about-page {
  min-height: 100vh;
  background: #fff;
  display: flex;
  flex-direction: column;
  color: #1e293b;
}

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

.about-hero {
  text-align: center;
  padding: 64px 24px 48px;
  max-width: 680px;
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
  margin-bottom: 24px;
}
.hero-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #2563eb;
}
.hero-title {
  font-size: clamp(1.8rem, 4vw, 2.5rem);
  font-weight: 700;
  margin: 0 0 16px;
  line-height: 1.25;
  letter-spacing: -0.02em;
  color: #1e293b;
}
.hero-subtitle {
  font-size: 1.02rem;
  color: #64748b;
  line-height: 1.8;
  margin: 0;
}

.about-section {
  padding: 48px 24px;
}
.section-alt {
  background: #f8f9fc;
}
.section-container {
  max-width: 960px;
  margin: 0 auto;
}
.section-heading {
  font-size: 1.35rem;
  font-weight: 700;
  margin: 0 0 8px;
  text-align: center;
  color: #1e293b;
}
.section-sub {
  text-align: center;
  color: #64748b;
  font-size: 0.92rem;
  margin: 0 0 32px;
  line-height: 1.7;
}

.mission-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 18px;
}
.mission-card {
  padding: 26px;
  border-radius: 14px;
  background: #fff;
  border: 1px solid #e5e9f1;
  transition: border-color 0.2s;
}
.mission-card:hover {
  border-color: #93b4f5;
}
.mission-icon {
  width: 40px;
  height: 40px;
  border-radius: 10px;
  background: #eaf1ff;
  color: #2563eb;
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 16px;
}
.mission-card h3 {
  font-size: 0.98rem;
  font-weight: 600;
  margin: 0 0 8px;
  color: #1e293b;
}
.mission-card p {
  font-size: 0.85rem;
  color: #64748b;
  line-height: 1.75;
  margin: 0;
}

.tech-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 14px;
}
.tech-card {
  padding: 20px;
  border-radius: 12px;
  background: #fff;
  border: 1px solid #e5e9f1;
  transition: border-color 0.2s;
}
.tech-card:hover {
  border-color: #93b4f5;
}
.tech-icon {
  width: 36px;
  height: 36px;
  border-radius: 9px;
  background: #eaf1ff;
  color: #2563eb;
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 12px;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.04em;
}
.tech-card h4 {
  font-size: 0.9rem;
  font-weight: 600;
  margin: 0 0 6px;
  color: #1e293b;
}
.tech-card p {
  font-size: 0.82rem;
  color: #64748b;
  line-height: 1.7;
  margin: 0;
}

.source-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
  max-width: 680px;
  margin: 0 auto;
}
.source-item {
  display: flex;
  gap: 14px;
  padding: 18px 20px;
  border-radius: 12px;
  background: #fff;
  border: 1px solid #e5e9f1;
  align-items: flex-start;
}
.source-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #2563eb;
  margin-top: 8px;
  flex-shrink: 0;
}
.source-item h4 {
  font-size: 0.9rem;
  font-weight: 600;
  margin: 0 0 4px;
  color: #1e293b;
}
.source-item p {
  font-size: 0.84rem;
  color: #64748b;
  line-height: 1.65;
  margin: 0;
}

.disclaimer-card {
  display: flex;
  gap: 18px;
  padding: 22px;
  border-radius: 12px;
  background: #fff;
  border: 1px solid #e5e9f1;
  max-width: 720px;
  margin: 0 auto;
}
.disclaimer-icon {
  width: 38px;
  height: 38px;
  border-radius: 10px;
  background: #eaf1ff;
  color: #2563eb;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.disclaimer-body p {
  font-size: 0.85rem;
  color: #64748b;
  line-height: 1.8;
  margin: 0 0 8px;
}
.disclaimer-body p:last-child {
  margin-bottom: 0;
}

.site-footer {
  text-align: center;
  padding: 22px 16px;
  font-size: 12px;
  color: #94a3b8;
  border-top: 1px solid #e5e9f1;
}

@media (max-width: 768px) {
  .mission-grid {
    grid-template-columns: 1fr;
  }
  .tech-grid {
    grid-template-columns: 1fr 1fr;
  }
  .about-hero {
    padding: 48px 20px 36px;
  }
}
@media (max-width: 640px) {
  .tech-grid {
    grid-template-columns: 1fr;
  }
  .site-nav {
    gap: 14px;
  }
  .nav-link {
    display: none;
  }
  .disclaimer-card {
    flex-direction: column;
    gap: 12px;
  }
}
</style>
