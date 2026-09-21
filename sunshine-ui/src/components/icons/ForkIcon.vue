<script setup lang="ts">
withDefaults(
  defineProps<{
    size?: number
  }>(),
  { size: 14 },
)
</script>

<template>
  <!-- 会话分叉：源节点在下、两条分支在上（git-fork 造型），与 CopyToggleIcon 同视觉体系 -->
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width="2"
    stroke-linecap="round"
    aria-hidden="true"
  >
    <circle cx="6" cy="5.5" r="2.5" />
    <circle cx="18" cy="5.5" r="2.5" />
    <circle cx="12" cy="18.5" r="2.5" />
    <path d="M18 8v2a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1V8" />
    <path d="M12 11v5" />
  </svg>
</template>
