<script setup lang="ts">
import { RouterLink } from 'vue-router'
import { NAV_ITEMS } from '../config/navigation'
import type { CurrentUser, PlatformInfo } from '../api/platform'

defineProps<{
  platform: PlatformInfo
  user: CurrentUser
}>()
</script>

<template>
  <header class="app-header">
    <div class="app-header__inner">
      <RouterLink to="/dashboard" class="brand" :aria-label="platform.name">
        <span class="brand__mark" aria-hidden="true">
          <svg viewBox="0 0 32 32" fill="none" stroke="currentColor" stroke-width="1.8"
            stroke-linecap="round">
            <circle cx="16" cy="16" r="3.2" />
            <path d="m13.7 13.7-4-4M18.3 13.7l4-4M13.7 18.3l-4 4M18.3 18.3l4 4" />
            <circle cx="7.6" cy="7.6" r="2.6" />
            <circle cx="24.4" cy="7.6" r="2.6" />
            <circle cx="7.6" cy="24.4" r="2.6" />
            <circle cx="24.4" cy="24.4" r="2.6" />
          </svg>
        </span>
        <span class="brand__text">
          <strong class="brand__name">{{ platform.name }}</strong>
          <small class="brand__slogan">{{ platform.slogan }}</small>
        </span>
      </RouterLink>

      <nav class="main-nav" aria-label="主导航">
        <RouterLink
          v-for="item in NAV_ITEMS"
          :key="item.path"
          :to="item.path"
          class="main-nav__link"
        >
          {{ item.label }}
        </RouterLink>
      </nav>

      <div class="account" :title="`${user.displayName}（${user.role}）`">
        <span class="account__avatar" aria-hidden="true">{{ user.avatarText }}</span>
        <span class="account__text">
          <small class="account__label">登录账号</small>
          <strong class="account__name">{{ user.account }}</strong>
        </span>
      </div>
    </div>
  </header>
</template>
