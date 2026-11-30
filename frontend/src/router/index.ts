import { createRouter, createWebHistory } from 'vue-router'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', redirect: '/dashboard' },
    {
      path: '/dashboard',
      name: 'dashboard',
      component: () => import('../views/DashboardView.vue'),
      meta: { title: '数据看板' },
    },
    {
      path: '/devices',
      name: 'devices',
      component: () => import('../views/DevicesView.vue'),
      meta: { title: '设备管理' },
    },
    {
      path: '/cockpit',
      name: 'cockpit',
      component: () => import('../views/CockpitView.vue'),
      meta: { title: '驾驶舱', immersive: true },
    },
    {
      path: '/wayline-editor',
      alias: '/waylines',
      name: 'wayline-editor',
      component: () => import('../views/WaylineEditorView.vue'),
      meta: { title: '航线管理', immersive: true },
    },
    {
      path: '/tasks',
      name: 'tasks',
      component: () => import('../views/TasksView.vue'),
      meta: { title: '任务管理' },
    },
    {
      path: '/sei-osd',
      name: 'sei-osd',
      component: () => import('../views/SeiOsdView.vue'),
      meta: { title: 'SEI 与 OSD' },
    },
    {
      path: '/media',
      name: 'media',
      component: () => import('../views/MediaView.vue'),
      meta: { title: '媒体管理' },
    },
    { path: '/:pathMatch(.*)*', redirect: '/dashboard' },
  ],
  scrollBehavior: () => ({ top: 0 }),
})

export default router
