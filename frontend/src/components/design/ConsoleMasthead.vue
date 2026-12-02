<script setup lang="ts">
/** 章节页眉：模块色编号签 + 浓缩中文标题 + 衬线引语，压成一条手册章节带。 */
defineProps<{
  no: string
  code: string
  title: string
  zh: string
  icon: string
  aside?: string
}>()
</script>

<template>
  <header class="af-masthead">
    <div class="af-masthead__body">
      <span class="af-masthead__tag">{{ no }} · {{ code }}</span>
      <h1 class="af-masthead__title">
        {{ zh }}<span class="af-masthead__en">{{ title }}</span>
      </h1>
      <p
        v-if="aside"
        class="af-masthead__aside"
      >
        {{ aside }}
      </p>
    </div>
    <div
      class="af-masthead__plate"
      aria-hidden="true"
    >
      <span class="af-masthead__hole" />
      <span class="af-masthead__chap">CHAPTER {{ no }}</span>
    </div>
  </header>
</template>

<style scoped>
.af-masthead {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 20px;
  margin: 0 0 22px;
  padding-bottom: 16px;
  border-bottom: 2px solid var(--af-ink);
}

.af-masthead__tag {
  display: inline-block;
  font-family: var(--af-font-display);
  font-weight: 700;
  font-size: 12px;
  letter-spacing: 0.14em;
  background: var(--af-module);
  color: var(--af-ink);
  border: 1px solid var(--af-ink);
  padding: 2px 9px;
  box-shadow: 1px 1px 0 var(--af-ink);
  margin-bottom: 10px;
}

.af-masthead__title {
  font-family: var(--af-font-display);
  font-size: 30px;
  font-weight: 700;
  letter-spacing: 0.02em;
  line-height: 1.1;
  margin: 0;
  display: flex;
  align-items: baseline;
  gap: 12px;
}

.af-masthead__en {
  font-family: var(--af-mono);
  font-size: 12px;
  font-weight: 400;
  letter-spacing: 0.1em;
  color: var(--af-text-faint);
  text-transform: uppercase;
}

.af-masthead__aside {
  font-size: 14px;
  font-style: italic;
  color: var(--af-text-dim);
  margin: 8px 0 0;
  max-width: 640px;
}

.af-masthead__plate {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  flex: none;
  padding-top: 4px;
}

.af-masthead__hole {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: var(--af-module);
  box-shadow: inset 0 0 0 1px var(--af-punch-ring), inset 1px 1px 0 var(--af-punch-inner);
}

.af-masthead__chap {
  font-family: var(--af-mono);
  font-size: 10px;
  letter-spacing: 0.14em;
  color: var(--af-text-faint);
}
</style>
