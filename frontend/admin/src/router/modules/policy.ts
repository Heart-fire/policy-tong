import { AppRouteRecord } from '@/types/router'

const ROLES = ['R_SUPER', 'R_ADMIN']

/** 问答管理（知识库、检索与运行观测） */
export const qaRoutes: AppRouteRecord = {
  name: 'PolicyAdmin',
  path: '/dashboard',
  component: '/index/index',
  redirect: '/dashboard/overview',
  meta: { title: '问答管理', icon: 'ri:questionnaire-line', roles: ROLES },
  children: [
    {
      path: 'overview', name: 'PolicyOverview', component: '/policy/dashboard',
      meta: { title: '概览', icon: 'ri:dashboard-line', keepAlive: false, fixedTab: true, roles: ROLES }
    },
    {
      path: 'knowledge', name: 'PolicyKnowledge', component: '/policy/knowledge',
      meta: { title: '知识库', icon: 'ri:book-open-line', keepAlive: false, roles: ROLES }
    },
    {
      path: 'snapshots', name: 'PolicySnapshots', component: '/policy/snapshots',
      meta: { title: '入库快照', icon: 'ri:archive-line', keepAlive: false, roles: ROLES }
    },
    {
      path: 'storage', name: 'PolicyStorage', component: '/policy/storage',
      meta: { title: '对象存储', icon: 'ri:hard-drive-3-line', keepAlive: false, roles: ROLES }
    },
    {
      path: 'users', name: 'PolicyUsers', component: '/policy/users',
      meta: { title: '用户与审计', icon: 'ri:user-settings-line', keepAlive: false, roles: ROLES }
    },
    {
      path: 'runs', name: 'PolicyRuns', component: '/policy/runs',
      meta: { title: '运行与模型', icon: 'ri:cpu-line', keepAlive: false, roles: ROLES }
    },
    {
      path: 'mcp', name: 'PolicyMcp', component: '/policy/mcp',
      meta: { title: 'MCP 工具', icon: 'ri:plug-line', keepAlive: false, roles: ROLES }
    }
  ]
}

/** 数据采集（站点、附件解析与调度） */
export const collectRoutes: AppRouteRecord = {
  name: 'PolicyCollect',
  path: '/collect',
  component: '/index/index',
  redirect: '/collect/sources',
  meta: { title: '数据采集', icon: 'ri:database-2-line', roles: ROLES },
  children: [
    {
      path: 'sources', name: 'PolicySources', component: '/policy/sources',
      meta: { title: '站点管理', icon: 'ri:global-line', keepAlive: false, roles: ROLES }
    },
    {
      path: 'sources/:siteCode', name: 'PolicySourceSite', component: '/policy/site-detail',
      meta: { title: '站点详情', icon: 'ri:global-line', keepAlive: false, isHide: true, roles: ROLES }
    },
    {
      path: 'captures/:siteCode/:runId', name: 'PolicyCaptureContent', component: '/policy/capture-content',
      meta: { title: '抓取内容', icon: 'ri:file-list-3-line', keepAlive: false, isHide: true, activePath: '/collect/sources', roles: ROLES }
    },
    {
      path: 'captures/:siteCode/:runId/:guideId', name: 'PolicyCaptureReader', component: '/policy/capture-content',
      meta: { title: '抓取正文', keepAlive: false, isHide: true, isHideTab: true, activePath: '/collect/sources', roles: ROLES }
    },
    {
      path: 'attachments', name: 'PolicyAttachments', component: '/policy/attachments',
      meta: { title: '附件解析', icon: 'ri:attachment-line', keepAlive: false, roles: ROLES }
    },
    {
      path: 'schedule', name: 'PolicySchedule', component: '/policy/schedule',
      meta: { title: '调度管理', icon: 'ri:calendar-schedule-line', keepAlive: false, roles: ROLES }
    }
  ]
}
