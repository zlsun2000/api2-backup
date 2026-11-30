export interface NavItem {
  path: string
  label: string
}

export const NAV_ITEMS: NavItem[] = [
  { path: '/dashboard', label: '数据看板' },
  { path: '/devices', label: '设备管理' },
  { path: '/cockpit', label: '驾驶舱' },
  { path: '/wayline-editor', label: '航线编辑器' },
  { path: '/tasks', label: '任务管理' },
  { path: '/sei-osd', label: 'SEI 与 OSD' },
  { path: '/media', label: '媒体管理' },
]
