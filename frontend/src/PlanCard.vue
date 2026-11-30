<script setup lang="ts">
import { ElButton, ElIcon } from 'element-plus'
import { Check, Van, House } from '@element-plus/icons-vue'
import { money, type Plan } from './types'
defineProps<{ plan: Plan; selected?: boolean; selectable?: boolean; busy?: boolean }>()
defineEmits<{ select: [id: string] }>()
</script>
<template>
  <article :class="['plan-card', { selected }]">
    <div class="plan-top">
      <div>
        <span v-if="selected" class="plan-selected"
          ><el-icon><Check /></el-icon>已选择</span
        >
        <h3>{{ plan.title }}</h3>
      </div>
      <span :class="['compliance', { invalid: !plan.compliant }]">{{
        plan.compliant ? '符合差标' : '不符合差标'
      }}</span>
    </div>
    <p class="plan-reason">{{ plan.reason }}</p>
    <ul class="offer-list">
      <li v-for="offer in plan.offers" :key="offer.id">
        <el-icon :size="18"><House v-if="offer.kind === 'HOTEL'" /><Van v-else /></el-icon>
        <div>
          <strong>{{ offer.name }}</strong>
          <p>{{ offer.detail }}</p>
          <small v-if="offer.kind === 'HOTEL'"
            >{{ money(offer.unitCents) }} / 晚 × {{ offer.quantity }} 晚</small
          >
        </div>
        <span class="offer-price">{{ money(offer.totalCents) }}</span>
      </li>
    </ul>
    <div v-if="!plan.compliant" class="validation-note">{{ plan.violations.join('；') }}</div>
    <div class="plan-total">
      <span>预估合计<small>模拟供应商报价</small></span
      ><strong>{{ money(plan.totalCents) }}</strong>
    </div>
    <el-button
      v-if="selectable"
      :type="selected ? 'primary' : 'default'"
      :disabled="!plan.compliant || selected || busy"
      @click="$emit('select', plan.id)"
      class="select-plan"
      >{{ selected ? '已选定此方案' : `选择${plan.title}方案` }}</el-button
    >
  </article>
</template>
