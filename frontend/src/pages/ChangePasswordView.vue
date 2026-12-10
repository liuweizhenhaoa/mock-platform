<script setup>
import { reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../store/auth'
import { useProjectStore } from '../store/project'

const auth = useAuthStore()
const store = useProjectStore()
const router = useRouter()

const form = reactive({ oldPassword: '', newPassword: '', confirmPassword: '' })
const loading = ref(false)

async function submit() {
  if (!form.oldPassword || !form.newPassword) {
    ElMessage.warning('请输入当前密码和新密码')
    return
  }
  if (form.newPassword.length < 8) {
    ElMessage.warning('新密码至少 8 位')
    return
  }
  if (form.newPassword === 'admin123') {
    ElMessage.warning('新密码不能使用默认密码 admin123')
    return
  }
  if (form.newPassword !== form.confirmPassword) {
    ElMessage.warning('两次输入的新密码不一致')
    return
  }
  loading.value = true
  try {
    await auth.changePassword(form.oldPassword, form.newPassword)
    ElMessage.success('密码已修改')
    try {
      if (!store.loading) await store.loadProjects()
    } catch (error) {
      // App.vue also reloads when mustChangePassword flips; a failed load should
      // not turn a successful password change into an error dialog.
    }
    router.replace('/')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '修改密码失败')
  } finally {
    loading.value = false
  }
}

async function logout() {
  await auth.logout()
  router.replace('/login')
}
</script>

<template>
  <div class="change-page">
    <el-card class="change-card" shadow="always">
      <div class="change-brand">修改初始密码</div>
      <p class="change-sub">
        账号 <b>{{ auth.user?.username }}</b> 仍在使用初始密码，修改后才能进入控制台。
      </p>
      <el-form @submit.prevent="submit">
        <el-form-item>
          <el-input
            v-model="form.oldPassword"
            type="password"
            placeholder="当前密码"
            size="large"
            show-password
            autocomplete="current-password"
          />
        </el-form-item>
        <el-form-item>
          <el-input
            v-model="form.newPassword"
            type="password"
            placeholder="新密码（至少 8 位，不能是 admin123）"
            size="large"
            show-password
            autocomplete="new-password"
          />
        </el-form-item>
        <el-form-item>
          <el-input
            v-model="form.confirmPassword"
            type="password"
            placeholder="确认新密码"
            size="large"
            show-password
            autocomplete="new-password"
            @keyup.enter="submit"
          />
        </el-form-item>
        <el-button type="primary" size="large" style="width: 100%" :loading="loading" @click="submit">
          修改密码并进入控制台
        </el-button>
      </el-form>
      <el-button text style="margin-top: 12px" @click="logout">退出登录</el-button>
    </el-card>
  </div>
</template>

<style scoped>
.change-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background:
    radial-gradient(720px 420px at 50% -10%, rgba(79, 91, 213, 0.12), transparent 68%),
    var(--pt-bg);
}
.change-card {
  width: 420px;
  padding: 14px 8px;
  border-radius: var(--pt-r-panel);
  border-color: var(--pt-line-soft);
  box-shadow: var(--pt-shadow);
}
.change-brand {
  font-size: 21px;
  font-weight: 700;
  letter-spacing: -0.2px;
  color: var(--pt-text);
}
.change-sub {
  color: var(--mp-text-secondary);
  margin: 6px 0 22px;
  font-size: 13px;
  line-height: 1.6;
}
</style>
