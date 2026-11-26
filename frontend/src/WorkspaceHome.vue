<script setup lang="ts">
import { user } from './api'
import OrganizationView from './OrganizationView.vue'
import TripList from './TripList.vue'
</script>
<template>
  <OrganizationView v-if="user?.role === 'ADMIN'" />
  <TripList v-else />
</template>
