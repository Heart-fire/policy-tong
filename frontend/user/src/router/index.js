import { createRouter, createWebHistory } from 'vue-router'

const routes = [
  {
    path: '/',
    component: () => import('../views/PolicyChat.vue'),
    children: [
      {
        path: 'kbs',
        name: 'KnowledgeBases',
        component: () => import('../views/KnowledgeBaseView.vue'),
        meta: {
          title: '知识库 - 政策通',
          description:
            '管理知识库、文档、成员与问答检索范围，支持上传 txt、md、docx、pdf 并自动解析入索引'
        }
      },
      {
        path: 'favorites',
        name: 'Favorites',
        component: () => import('../views/FavoritesOutlet.vue'),
        meta: {
          title: '收藏夹 - 政策通',
          description: '查看和管理收藏的政策问答'
        }
      }
    ],
    meta: {
      title: '政策通 · 政策问答与写作助手',
      description:
        '政策智能问答与写作平台，支持快速回答与深度思考查证（知识库与公开官方资料），回答附原文引用'
    }
  },
  {
    path: '/policy-chat',
    name: 'PolicyChat',
    redirect: (to) => ({ path: '/', query: to.query })
  },
  {
    path: '/research-agent',
    name: 'ResearchAgent',
    redirect: (to) => ({ path: '/', query: to.query })
  },
  {
    path: '/docs/:doc?',
    name: 'Documentation',
    component: () => import('../views/Documentation.vue'),
    meta: {
      title: '文档 - 政策通',
      description: '政策通文档：产品介绍、部署、架构、入库与检索流程、评测与 API 参考'
    }
  },
  {
    path: '/about',
    name: 'About',
    component: () => import('../views/About.vue'),
    meta: {
      title: '关于 - 政策通',
      description: '了解政策通：AI 驱动的政策咨询平台，让每个人都能读懂政策'
    }
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

// 全局导航守卫，设置文档标题
router.beforeEach((to, from, next) => {
  if (to.meta.title) {
    document.title = to.meta.title
  }
  next()
})

export default router
