<script setup>
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../store/auth'

const auth = useAuthStore()
const router = useRouter()
const route = useRoute()

const form = reactive({ username: '', password: '' })
const loading = ref(false)

async function submit() {
  if (!form.username || !form.password) {
    ElMessage.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  try {
    const data = await auth.login(form.username, form.password)
    if (data.mustChangePassword) {
      ElMessage.warning('请先修改初始密码')
      router.replace('/change-password')
      return
    }
    ElMessage.success('登录成功')
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/'
    router.replace(redirect)
  } catch (error) {
    if (error.response?.status === 401) {
      ElMessage.error('用户名或密码错误')
    } else {
      ElMessage.error(error.response?.data?.message || '登录失败')
    }
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <el-card class="login-card" shadow="always">
      <div class="login-brand">Mock Platform</div>
      <p class="login-sub">团队内部 Mock 平台 · 请先登录</p>
      <el-form @submit.prevent="submit">
        <el-form-item>
          <el-input v-model="form.username" placeholder="用户名" size="large" autocomplete="username" />
        </el-form-item>
        <el-form-item>
          <el-input
            v-model="form.password"
            type="password"
            placeholder="密码"
            size="large"
            show-password
            autocomplete="current-password"
            @keyup.enter="submit"
          />
        </el-form-item>
        <el-button type="primary" size="large" style="width: 100%" :loading="loading" @click="submit">
          登录
        </el-button>
      </el-form>
      <p class="login-hint">
        默认本机单用户模式免登录，打开即进入控制台。只有配置了账号（MOCK_ADMIN_PASSWORD）
        或绑定非 127.0.0.1/::1 时才需要登录。多人或对外访问必须开启认证。
      </p>
    </el-card>
  </div>
</template>

<style scoped>
.login-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: radial-gradient(circle at 30% 20%, #1d3557 0%, #0b1220 55%, #070b12 100%);
}
.login-card {
  width: 380px;
  padding: 12px 8px;
}
.login-brand {
  font-size: 24px;
  font-weight: 700;
  color: #1d3557;
}
.login-sub {
  color: #6b7280;
  margin: 6px 0 24px;
  font-size: 13px;
}
.login-hint {
  margin-top: 18px;
  font-size: 12px;
  line-height: 1.6;
  color: #9ca3af;
}
</style>
