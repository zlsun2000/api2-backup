/**
 * 本地示例设备数据。
 * category: aircraft（无人机）/ dock（机场）
 * status: online / offline
 * 所有型号、SN、区域均为演示用虚构数据。
 */
const DEVICES = [
  {
    id: 'd-1001',
    name: '巡检无人机 01',
    model: 'Matrice 350 RTK',
    category: 'aircraft',
    sn: '1581F5FKD24A00A3E001',
    status: 'online',
    firmware: 'v10.01.0807',
    region: '华东 · 杭州基地',
    lastSeen: '今天 10:42',
  },
  {
    id: 'd-1002',
    name: '巡检无人机 02',
    model: 'Matrice 350 RTK',
    category: 'aircraft',
    sn: '1581F5FKD24A00A3E002',
    status: 'online',
    firmware: 'v10.01.0807',
    region: '华东 · 杭州基地',
    lastSeen: '今天 10:41',
  },
  {
    id: 'd-1003',
    name: '测绘无人机 01',
    model: 'Matrice 30T',
    category: 'aircraft',
    sn: '1ZN6C5CD0A0000A0A003',
    status: 'offline',
    firmware: 'v09.00.0703',
    region: '华南 · 深圳基地',
    lastSeen: '昨天 18:26',
  },
  {
    id: 'd-1004',
    name: '应急无人机 01',
    model: 'Matrice 4E',
    category: 'aircraft',
    sn: '1581F4HEB25300A0A004',
    status: 'online',
    firmware: 'v12.00.0412',
    region: '华北 · 北京基地',
    lastSeen: '今天 10:39',
  },
  {
    id: 'd-1005',
    name: '机场 A',
    model: 'DJI Dock 3',
    category: 'dock',
    sn: '7CTDM5A0A0000A0A005',
    status: 'online',
    firmware: 'v11.02.0301',
    region: '华东 · 杭州基地',
    lastSeen: '今天 10:42',
  },
  {
    id: 'd-1006',
    name: '机场 B',
    model: 'DJI Dock 3',
    category: 'dock',
    sn: '7CTDM5A0A0000A0A006',
    status: 'offline',
    firmware: 'v11.02.0301',
    region: '华南 · 深圳基地',
    lastSeen: '3 天前 09:12',
  },
  {
    id: 'd-1007',
    name: '教学无人机 01',
    model: 'Mavic 3 Enterprise',
    category: 'aircraft',
    sn: '1581F6QDB24200A0A007',
    status: 'offline',
    firmware: 'v11.00.0503',
    region: '西南 · 成都培训中心',
    lastSeen: '2026-11-27 16:40',
  },
  {
    id: 'd-1008',
    name: '备用无人机',
    model: 'Matrice 350 RTK',
    category: 'aircraft',
    sn: '1581F5FKD24A00A3E008',
    status: 'online',
    firmware: 'v10.01.0712',
    region: '华东 · 杭州基地',
    lastSeen: '今天 10:35',
  },
];

// 允许在 Node 中直接 require，用于本地校验筛选逻辑。
if (typeof module !== 'undefined' && module.exports) {
  module.exports = { DEVICES };
}
