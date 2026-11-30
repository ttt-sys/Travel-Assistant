import { createApp, h } from 'vue'
import { createRouter, createWebHashHistory } from 'vue-router'
import { ElConfigProvider } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import './style.css'
import App from './App.vue'
import WorkspaceHome from './WorkspaceHome.vue'

const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/', component: WorkspaceHome },
    { path: '/new', component: () => import('./TripForm.vue') },
    { path: '/runtime/releases', component: () => import('./ReleaseView.vue') },
    { path: '/runtime/metrics', component: () => import('./RuntimeMetricsView.vue') },
    { path: '/runtime', component: () => import('./RuntimeView.vue') },
    { path: '/tasks', component: () => import('./TaskCenter.vue') },
    { path: '/assistant', component: () => import('./ConversationView.vue') },
    { path: '/knowledge', component: () => import('./KnowledgeView.vue') },
    { path: '/capabilities', component: () => import('./CapabilitiesView.vue') },
    { path: '/trips/:id/edit', component: () => import('./TripForm.vue') },
    { path: '/trips/:id', component: () => import('./TripDetail.vue') },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
})
createApp({ render: () => h(ElConfigProvider, { locale: zhCn }, () => h(App)) })
  .use(router)
  .mount('#app')
