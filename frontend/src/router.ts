import { createRouter, createWebHistory } from 'vue-router'
import { hasSession, onSessionClear } from './lib/session'
import LoginPage from './pages/LoginPage.vue'
import TasksPage from './pages/TasksPage.vue'
import TaskPage from './pages/TaskPage.vue'
import TracePage from './pages/TracePage.vue'
import KnowledgeBasesPage from './pages/KnowledgeBasesPage.vue'
import KnowledgeBasePage from './pages/KnowledgeBasePage.vue'
import McpServersPage from './pages/McpServersPage.vue'
import McpServerDetailPage from './pages/McpServerDetailPage.vue'
import AgentsPage from './pages/AgentsPage.vue'
import AgentPage from './pages/AgentPage.vue'
import ApprovalsPage from './pages/ApprovalsPage.vue'

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', component: LoginPage },
    { path: '/tasks', component: TasksPage },
    { path: '/approvals', component: ApprovalsPage },
    { path: '/agents', component: AgentsPage },
    { path: '/agents/:agentId', component: AgentPage },
    { path: '/knowledge-bases', component: KnowledgeBasesPage },
    { path: '/knowledge-bases/:kbId', component: KnowledgeBasePage },
    { path: '/mcp-servers', component: McpServersPage },
    { path: '/mcp-servers/:serverId', component: McpServerDetailPage },
    { path: '/agents/:agentId/run', component: TasksPage },
    { path: '/tasks/:taskId/trace', component: TracePage },
    { path: '/tasks/:taskId', component: TaskPage },
    { path: '/:pathMatch(.*)*', redirect: '/tasks' },
  ],
})

router.beforeEach(to => {
  if (to.path !== '/login' && !hasSession()) return { path: '/login', query: { redirect: to.fullPath } }
  if (to.path === '/login' && hasSession()) return '/tasks'
})
// setSession clears previous-owner state synchronously before installing the new JWT.
// Redirect only if that synchronous transition actually leaves us unauthenticated.
onSessionClear(() => { queueMicrotask(() => { if (!hasSession()) void router.replace('/login') }) })
