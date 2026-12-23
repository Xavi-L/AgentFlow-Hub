<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { approvalApi, onApprovalsChanged } from './lib/approval-api'
import { session, clearSession, hasSession } from './lib/session'

const route = useRoute()
const pendingApprovalCount = ref(0)
let disposed = false
let badgeController: AbortController | undefined

async function refreshPendingCount() {
  if (!hasSession()) {
    pendingApprovalCount.value = 0
    return
  }
  badgeController?.abort()
  const current = new AbortController()
  badgeController = current
  try {
    const result = await approvalApi.list('PENDING', 1, 1, current.signal)
    if (!disposed && current === badgeController) {
      pendingApprovalCount.value = Number(result.total) || 0
    }
  } catch {
    // Nav badge refresh is best-effort and never blocks primary workflows.
  }
}

watch(() => [session.token, route.fullPath], () => { void refreshPendingCount() }, { immediate: true })
const removeListener = onApprovalsChanged(() => { void refreshPendingCount() })
onBeforeUnmount(() => {
  disposed = true
  badgeController?.abort()
  removeListener()
})
</script>

<template>
  <div class="app-shell">
    <header class="topbar">
      <RouterLink to="/tasks" class="brand"><span class="brand-symbol">A</span> AgentFlow <span class="brand-hub">HUB</span></RouterLink>
      <nav v-if="session.token" aria-label="主导航">
        <RouterLink to="/tasks">任务</RouterLink>
        <RouterLink to="/approvals" class="nav-approvals-link" data-testid="nav-approvals">
          待审批
          <span v-if="pendingApprovalCount > 0" class="nav-badge" data-testid="nav-approvals-badge">{{ pendingApprovalCount }}</span>
        </RouterLink>
        <RouterLink to="/agents">Agent</RouterLink>
        <RouterLink to="/knowledge-bases">知识库</RouterLink>
        <RouterLink to="/mcp-servers">MCP 工具</RouterLink>
        <span class="account">{{ session.user?.displayName || session.user?.username }}</span>
        <button class="text-button" @click="clearSession()">退出登录</button>
      </nav>
      <span v-else class="muted">任务执行与 Trace</span>
    </header>
    <main><RouterView :key="$route.fullPath" /></main>
  </div>
</template>
