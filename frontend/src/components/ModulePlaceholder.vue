<script setup lang="ts">
defineProps<{
  title: string
  description: string
  tag: string
}>()
</script>

<template>
  <section class="module-page">
    <header class="module-page__header">
      <p class="module-page__eyebrow">{{ tag }}</p>
      <h1 class="module-page__title">{{ title }}</h1>
      <p class="module-page__description">{{ description }}</p>
    </header>

    <div class="module-page__canvas">
      <div class="module-page__canvas-inner">
        <svg class="module-page__icon" viewBox="0 0 64 64" fill="none" stroke="currentColor"
          stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <circle cx="32" cy="32" r="23" stroke-dasharray="4 5" opacity="0.55" />
          <circle cx="32" cy="32" r="13" opacity="0.8" />
          <circle cx="32" cy="32" r="3" fill="currentColor" stroke="none" />
          <path d="M32 4v9M32 51v9M4 32h9M51 32h9" />
          <path d="m21 21-5-5M43 21l5-5M21 43l-5 5M43 43l5 5" opacity="0.7" />
        </svg>
        <p class="module-page__status">MODULE READY</p>
        <h2>页面内容待填充</h2>
        <p class="module-page__hint">
          「{{ title }}」模块框架已就位，后续将在这里接入业务数据与交互。
        </p>
      </div>
    </div>
  </section>
</template>
