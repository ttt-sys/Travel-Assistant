import { createApp } from 'vue'
import { createRouter, createWebHashHistory } from 'vue-router'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import './style.css'
import App from './App.vue'
import WorkspaceHome from './WorkspaceHome.vue'
import TripForm from './TripForm.vue'
import TripDetail from './TripDetail.vue'

const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/', component: WorkspaceHome },
    { path: '/new', component: TripForm },
    { path: '/assistant', component: () => import('./ConversationView.vue') },
    { path: '/knowledge', component: () => import('./KnowledgeView.vue') },
    { path: '/capabilities', component: () => import('./CapabilitiesView.vue') },
    { path: '/trips/:id/edit', component: TripForm },
    { path: '/trips/:id', component: TripDetail },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
})
createApp(App).use(router).use(ElementPlus, { locale: zhCn }).mount('#app')
