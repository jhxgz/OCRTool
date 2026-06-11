<template>
  <div class="dashboard">
    <header class="header">
      <div class="header-content">
        <h1>招聘软件消息扫描</h1>
        <p class="subtitle">支持实时窗口扫描，也支持上传 HR 提供的截图进行离线测试（无需企业账号）</p>
      </div>
      <div class="header-actions">
        <el-tag :type="backendOnline ? 'success' : 'danger'" effect="plain">
          后端 {{ backendOnline ? '在线' : '离线' }}
        </el-tag>
        <el-upload
          :show-file-list="false"
          accept="image/png,image/jpeg,image/jpg"
          :before-upload="handleUpload"
        >
          <el-button size="large">
            <el-icon><Upload /></el-icon>
            上传截图测试
          </el-button>
        </el-upload>
        <el-button type="primary" size="large" :loading="scanning" @click="handleScan">
          <el-icon v-if="!scanning"><Search /></el-icon>
          {{ scanning ? '扫描中...' : '开始扫描' }}
        </el-button>
      </div>
    </header>

    <main class="main">
      <el-alert
        v-if="lastResult && !lastResult.success"
        :title="lastResult.message"
        type="error"
        show-icon
        :closable="false"
        class="alert"
      />

      <div v-if="lastResult?.success" class="stats">
        <el-statistic title="候选人数量" :value="lastResult.candidateCount" />
        <el-statistic title="未读会话" :value="unreadCount" />
        <el-statistic title="耗时 (ms)" :value="lastResult.elapsedMs" />
        <el-statistic v-if="lastResult.windowTitle" title="窗口标题">
          <template #default>
            <span class="window-title">{{ lastResult.windowTitle }}</span>
          </template>
        </el-statistic>
      </div>

      <el-table
        v-if="candidates.length"
        :data="candidates"
        stripe
        border
        class="candidate-table"
        :row-class-name="rowClassName"
        empty-text="暂无数据，点击「开始扫描」"
      >
        <el-table-column label="未读" width="80" align="center">
          <template #default="{ row }">
            <el-badge v-if="row.hasUnreadBadge || row.unreadCount > 0" :value="row.unreadCount || ''" :max="99">
              <el-icon color="#f56c6c" :size="20"><Bell /></el-icon>
            </el-badge>
            <span v-else class="read-dot">·</span>
          </template>
        </el-table-column>

        <el-table-column prop="name" label="姓名" width="120">
          <template #default="{ row }">
            <span class="name">{{ row.name || '—' }}</span>
          </template>
        </el-table-column>

        <el-table-column prop="jobTitle" label="沟通职位" min-width="220" show-overflow-tooltip />

        <el-table-column prop="lastMessage" label="最新消息" min-width="260" show-overflow-tooltip />

        <el-table-column prop="messageTime" label="时间" width="100" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.messageTime" size="small" type="info">{{ row.messageTime }}</el-tag>
            <span v-else>—</span>
          </template>
        </el-table-column>
      </el-table>

      <el-empty v-else-if="!scanning && !lastResult" description="上传 HR 截图，或配置 test-image-path 后点击「开始扫描」" />

      <!-- 卡片视图（移动端友好） -->
      <div v-if="candidates.length" class="card-list">
        <el-card
          v-for="(item, idx) in candidates"
          :key="idx"
          shadow="hover"
          :class="{ unread: item.hasUnreadBadge || item.unreadCount > 0 }"
        >
          <div class="card-header">
            <span class="card-name">{{ item.name || '未知' }}</span>
            <el-tag v-if="item.messageTime" size="small">{{ item.messageTime }}</el-tag>
          </div>
          <div v-if="item.jobTitle" class="card-job">{{ item.jobTitle }}</div>
          <div class="card-msg">{{ item.lastMessage || '（无消息内容）' }}</div>
          <el-badge v-if="item.unreadCount > 0" :value="item.unreadCount" class="card-badge" />
        </el-card>
      </div>
    </main>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { Search, Bell, Upload } from '@element-plus/icons-vue'
import { triggerScan, checkHealth, uploadScan } from '../api/scan.js'

const scanning = ref(false)
const backendOnline = ref(false)
const lastResult = ref(null)
const candidates = ref([])

const unreadCount = computed(() =>
  candidates.value.filter(c => c.hasUnreadBadge || c.unreadCount > 0).length
)

function rowClassName({ row }) {
  return row.hasUnreadBadge || row.unreadCount > 0 ? 'unread-row' : ''
}

async function handleScan() {
  await runScan(triggerScan())
}

function handleUpload(file) {
  runScan(uploadScan(file))
  return false
}

async function runScan(promise) {
  scanning.value = true
  try {
    const { data } = await promise
    lastResult.value = data
    candidates.value = data.candidates || []
    if (data.success) {
      ElMessage.success(`扫描完成，识别 ${data.candidateCount} 位候选人`)
    } else {
      ElMessage.warning(data.message)
    }
  } catch (e) {
    ElMessage.error('请求失败，请确认后端已启动 (localhost:8080)')
    backendOnline.value = false
  } finally {
    scanning.value = false
  }
}

onMounted(async () => {
  try {
    await checkHealth()
    backendOnline.value = true
  } catch {
    backendOnline.value = false
  }
})
</script>

<style scoped>
.dashboard {
  max-width: 1200px;
  margin: 0 auto;
  padding: 24px;
}

.header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
  margin-bottom: 24px;
  flex-wrap: wrap;
}

.header h1 {
  font-size: 24px;
  color: #1a1a2e;
}

.subtitle {
  color: #666;
  margin-top: 8px;
  font-size: 14px;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 12px;
}

.main {
  background: #fff;
  border-radius: 12px;
  padding: 24px;
  box-shadow: 0 2px 12px rgba(0, 0, 0, 0.06);
}

.alert {
  margin-bottom: 16px;
}

.stats {
  display: flex;
  gap: 32px;
  margin-bottom: 24px;
  flex-wrap: wrap;
}

.window-title {
  font-size: 13px;
  color: #606266;
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.candidate-table {
  width: 100%;
}

:deep(.unread-row) {
  background-color: #fef0f0 !important;
}

:deep(.unread-row:hover > td) {
  background-color: #fde2e2 !important;
}

.name {
  font-weight: 600;
}

.read-dot {
  color: #dcdfe6;
  font-size: 24px;
  line-height: 1;
}

.card-list {
  display: none;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 16px;
  margin-top: 24px;
}

.card-list .unread {
  border-left: 4px solid #f56c6c;
}

.card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 8px;
}

.card-name {
  font-weight: 600;
  font-size: 16px;
}

.card-job {
  color: #909399;
  font-size: 13px;
  margin-bottom: 8px;
}

.card-msg {
  color: #303133;
  font-size: 14px;
}

@media (max-width: 768px) {
  .candidate-table {
    display: none;
  }
  .card-list {
    display: grid;
  }
}
</style>
