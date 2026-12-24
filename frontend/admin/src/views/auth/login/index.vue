<!-- 管理员登录：沿用政策通原登录界面设计（左蓝渐变品牌区 + 右账号密码表单） -->
<template>
  <div class="admin-login">
    <section class="login-card" role="main">
      <aside class="login-aside" aria-hidden="true">
        <div class="aside-brand">
          <img :src="logoUrl" alt="政策通" />
          <span>政策通</span>
        </div>
        <div class="aside-copy">
          <h3>让政策查询<br />像聊天一样简单</h3>
          <p>基于政策知识库的智能问答，回答附带原文依据。</p>
        </div>
        <ul class="aside-points">
          <li><ArtSvgIcon icon="ri:chat-3-line" /><span>政策问答，逐条引用原文</span></li>
          <li><ArtSvgIcon icon="ri:focus-3-line" /><span>深度思考，拆解办理条件与材料</span></li>
          <li><ArtSvgIcon icon="ri:star-line" /><span>登录后同步对话历史与收藏</span></li>
        </ul>
      </aside>

      <div class="login-main">
        <header class="login-heading">
          <span class="eyebrow">管理员登录</span>
          <h2>欢迎回来</h2>
          <p>使用政策通管理员账号登录管理后台。</p>
        </header>

        <form class="login-form" novalidate @submit.prevent="handleSubmit">
          <div class="field">
            <label for="admin-login-username">用户名</label>
            <div class="input-wrap">
              <ArtSvgIcon icon="ri:user-line" class="input-icon" />
              <input
                id="admin-login-username"
                ref="usernameInput"
                v-model.trim="form.username"
                name="username"
                autocomplete="username"
                maxlength="32"
                placeholder="请输入管理员用户名"
                :disabled="loading"
              />
            </div>
          </div>
          <div class="field">
            <label for="admin-login-password">密码</label>
            <div class="input-wrap">
              <ArtSvgIcon icon="ri:lock-line" class="input-icon" />
              <input
                id="admin-login-password"
                v-model="form.password"
                name="password"
                :type="showPassword ? 'text' : 'password'"
                autocomplete="current-password"
                maxlength="128"
                placeholder="请输入密码"
                :disabled="loading"
              />
              <button type="button" class="eye" :aria-label="showPassword ? '隐藏密码' : '显示密码'" tabindex="-1" @click="showPassword = !showPassword">
                <ArtSvgIcon :icon="showPassword ? 'ri:eye-off-line' : 'ri:eye-line'" />
              </button>
            </div>
          </div>

          <p v-if="error" class="login-error" role="alert">{{ error }}</p>

          <button type="submit" class="submit" :disabled="loading">
            {{ loading ? '登录中…' : '登录' }}
          </button>
        </form>

        <p class="login-foot">仅管理员账号可访问，普通账号请先用管理员账号登录。</p>
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
  import logoUrl from '@imgs/common/logo.svg'
  import { HttpError } from '@/utils/http/error'
  import { fetchLogin, fetchGetUserInfo } from '@/api/auth'
  import { useUserStore } from '@/store/modules/user'

  defineOptions({ name: 'Login' })

  const userStore = useUserStore()
  const router = useRouter()
  const route = useRoute()
  const usernameInput = ref<HTMLInputElement | null>(null)
  const form = reactive({ username: '', password: '' })
  const showPassword = ref(false)
  const loading = ref(false)
  const error = ref('')

  const handleSubmit = async () => {
    error.value = ''
    if (!form.username || !form.password) {
      error.value = '请输入用户名和密码'
      return
    }
    loading.value = true
    try {
      const { token, refreshToken } = await fetchLogin({ userName: form.username, password: form.password })
      userStore.setToken(token || 'session', refreshToken)
      userStore.setLoginStatus(true)
      const redirect = route.query.redirect as string
      router.push(redirect && redirect !== '/' ? redirect : '/')
    } catch (e: any) {
      error.value = e instanceof HttpError ? e.message : (e?.message || '登录失败，请稍后重试')
    } finally {
      loading.value = false
    }
  }

  onMounted(async () => {
    // 已有同源管理员会话时直接进入后台，避免登录页滞留。
    try {
      const info = await fetchGetUserInfo()
      userStore.setUserInfo(info)
      userStore.setToken('session')
      userStore.setLoginStatus(true)
      const redirect = route.query.redirect as string
      router.replace(redirect && redirect !== '/' ? redirect : '/')
      return
    } catch {
      // 无会话或非管理员，停留在登录页
    }
    nextTick(() => usernameInput.value?.focus())
  })
</script>

<style scoped lang="scss">
  .admin-login {
    min-height: 100vh;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 24px;
    background: linear-gradient(160deg, #eef4ff 0%, #f7f9fc 55%, #eef2f8 100%);
  }
  .login-card {
    width: min(860px, 100%);
    display: grid;
    grid-template-columns: 360px minmax(0, 1fr);
    overflow: hidden;
    border-radius: 24px;
    background: #fff;
    box-shadow: 0 30px 90px #0f172a24;
  }
  .login-aside {
    position: relative;
    display: flex;
    flex-direction: column;
    gap: 28px;
    overflow: hidden;
    padding: 34px 30px 30px;
    background: linear-gradient(158deg, #16295f 0%, #2149b8 52%, #2f6fe4 100%);
    color: #fff;
  }
  .login-aside::before {
    content: '';
    position: absolute;
    inset: 0;
    background-image: radial-gradient(rgb(255 255 255 / 16%) 1px, transparent 1px);
    background-size: 18px 18px;
    mask-image: linear-gradient(180deg, rgb(0 0 0 / 85%), transparent 72%);
    pointer-events: none;
  }
  .login-aside::after {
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
  .aside-brand {
    position: relative;
    display: flex;
    align-items: center;
    gap: 10px;
    font-size: 18px;
    font-weight: 700;
    letter-spacing: 0.02em;
  }
  .aside-brand img {
    width: 36px;
    height: 36px;
    padding: 5px;
    border-radius: 10px;
    background: rgb(255 255 255 / 92%);
    box-sizing: border-box;
  }
  .aside-copy {
    position: relative;
    margin-top: 12px;
  }
  .aside-copy h3 {
    margin: 0 0 12px;
    font-size: 26px;
    font-weight: 700;
    line-height: 1.42;
  }
  .aside-copy p {
    margin: 0;
    font-size: 13px;
    line-height: 1.8;
    color: rgb(255 255 255 / 76%);
  }
  .aside-points {
    position: relative;
    display: grid;
    gap: 14px;
    margin: auto 0 0;
    padding: 0;
    list-style: none;
  }
  .aside-points li {
    display: flex;
    align-items: center;
    gap: 10px;
    font-size: 13px;
    color: rgb(255 255 255 / 88%);
  }
  .aside-points :deep(.art-svg-icon) {
    flex: none;
    width: 28px;
    height: 28px;
    border-radius: 9px;
    padding: 6px;
    box-sizing: border-box;
    background: rgb(255 255 255 / 14%);
    font-size: 14px;
  }
  .login-main {
    display: flex;
    flex-direction: column;
    justify-content: center;
    padding: 44px 42px 36px;
  }
  .login-heading {
    display: grid;
    gap: 8px;
    margin-bottom: 24px;
  }
  .eyebrow {
    justify-self: start;
    padding: 3px 10px;
    border-radius: 999px;
    background: #eef4ff;
    color: #265bdc;
    font-size: 12px;
    font-weight: 600;
    letter-spacing: 0.06em;
  }
  .login-heading h2 {
    margin: 2px 0 0;
    color: #0f172a;
    font-size: 26px;
    font-weight: 700;
  }
  .login-heading p {
    margin: 0;
    color: #64748b;
    font-size: 14px;
    line-height: 1.7;
  }
  .login-form {
    display: grid;
    gap: 16px;
  }
  .field {
    display: grid;
    gap: 7px;
  }
  .field label {
    color: #334155;
    font-size: 13px;
    font-weight: 600;
  }
  .input-wrap {
    position: relative;
    display: flex;
    align-items: center;
    height: 48px;
    border: 1px solid #dbe2ea;
    border-radius: 12px;
    background: #f8fafc;
    transition: border-color 140ms ease, background-color 140ms ease, box-shadow 140ms ease;
  }
  .input-wrap:focus-within {
    border-color: #2563eb;
    background: #fff;
    box-shadow: 0 0 0 4px #2563eb1a;
  }
  .input-icon {
    position: absolute;
    left: 14px;
    color: #94a3b8;
    font-size: 16px;
    pointer-events: none;
  }
  .input-wrap:focus-within .input-icon {
    color: #2563eb;
  }
  .input-wrap input {
    width: 100%;
    height: 100%;
    padding: 0 44px 0 42px;
    border: 0;
    outline: 0;
    background: transparent;
    color: #0f172a;
    font-size: 15px;
  }
  .input-wrap input::placeholder {
    color: #94a3b8;
  }
  .eye {
    position: absolute;
    right: 7px;
    display: grid;
    place-items: center;
    width: 34px;
    height: 34px;
    border: 0;
    border-radius: 9px;
    background: transparent;
    color: #64748b;
    cursor: pointer;
  }
  .eye:hover {
    background: #eef2f7;
    color: #1e293b;
  }
  .login-error {
    margin: 0;
    padding: 9px 12px;
    border: 1px solid #fecaca;
    border-radius: 10px;
    background: #fef2f2;
    color: #b42336;
    font-size: 13px;
  }
  .submit {
    height: 48px;
    margin-top: 4px;
    border: 0;
    border-radius: 12px;
    background: linear-gradient(135deg, #2f6fe4 0%, #2250c8 100%);
    color: #fff;
    font-size: 15px;
    font-weight: 600;
    letter-spacing: 0.02em;
    box-shadow: 0 10px 22px #2563eb3d;
    cursor: pointer;
    transition: filter 140ms ease;
  }
  .submit:hover:not(:disabled) {
    filter: brightness(1.05);
  }
  .submit:disabled {
    background: #93b4f5;
    box-shadow: none;
    cursor: default;
  }
  .login-foot {
    margin: 18px 0 0;
    color: #94a3b8;
    font-size: 12px;
  }
  @media (max-width: 760px) {
    .login-card {
      grid-template-columns: 1fr;
    }
    .login-aside {
      gap: 12px;
      padding: 20px 22px 18px;
    }
    .aside-copy {
      margin-top: 0;
    }
    .aside-copy h3 {
      margin: 0;
      font-size: 19px;
    }
    .aside-copy h3 br {
      display: none;
    }
    .aside-copy p,
    .aside-points {
      display: none;
    }
    .login-main {
      padding: 26px 22px 24px;
    }
    .login-heading h2 {
      font-size: 22px;
    }
  }
</style>
