<script setup lang="ts">
withDefaults(
  defineProps<{
    size?: number
  }>(),
  { size: 14 },
)
</script>

<template>
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 16 16"
    fill="none"
    stroke="currentColor"
    stroke-width="1.4"
    stroke-linecap="round"
    aria-hidden="true"
  >
    <path d="M4 2v5.5A2.5 2.5 0 0 0 6.5 10H12" />
    <path d="M12 2v5.5A2.5 2.5 0 0 1 9.5 10H4" />
    <circle cx="4" cy="2" r="1.6" stroke="none" fill="currentColor" />
    <circle cx="12" cy="2" r="1.6" stroke="none" fill="currentColor" />
  </svg>
</template>
