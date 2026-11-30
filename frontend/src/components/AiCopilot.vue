<script setup lang="ts">
import { ref } from 'vue'

const isOpen = ref(false)
</script>

<template>
  <div class="ai-copilot">
    <Transition name="copilot-panel">
      <section v-if="isOpen" class="ai-copilot__panel" aria-label="AI Copilot 预览">
        <header class="ai-copilot__panel-head">
          <span class="ai-copilot__panel-icon" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"
              stroke-linecap="round" stroke-linejoin="round">
              <path d="M12 3.5 13.6 9l5.4 1.6-5.4 1.7L12 17.8l-1.6-5.5L5 10.6 10.4 9 12 3.5Z" />
              <path d="M18.5 16.5l.7 2.3 2.3.7-2.3.7-.7 2.3-.7-2.3-2.3-.7 2.3-.7.7-2.3Z" />
            </svg>
          </span>
          <div class="ai-copilot__panel-title">
            <h2>AI Copilot</h2>
            <p>智能飞行助手 · 预览</p>
          </div>
          <button
            type="button"
            class="ai-copilot__close"
            aria-label="关闭 AI Copilot"
            @click="isOpen = false"
          >
            ×
          </button>
        </header>
        <p class="ai-copilot__body">
          AI 助手正在接入中，后续将支持飞行数据问答、任务规划与异常处置建议。
        </p>
        <div class="ai-copilot__hint">框架预览 · 功能待接入</div>
      </section>
    </Transition>

    <button
      type="button"
      class="ai-copilot__fab"
      :aria-expanded="isOpen"
      aria-label="打开 AI Copilot"
      @click="isOpen = !isOpen"
    >
      <svg class="ai-copilot__fab-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
        stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <path d="M12 3.5 13.6 9l5.4 1.6-5.4 1.7L12 17.8l-1.6-5.5L5 10.6 10.4 9 12 3.5Z" />
        <path d="M18.5 16.5l.7 2.3 2.3.7-2.3.7-.7 2.3-.7-2.3-2.3-.7 2.3-.7.7-2.3Z" />
      </svg>
      <span class="ai-copilot__label">AI Copilot</span>
    </button>
  </div>
</template>
