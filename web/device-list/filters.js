/**
 * 设备筛选逻辑，独立于 DOM，便于在浏览器与 Node 中复用/测试。
 */

/**
 * 按在线状态和关键字筛选设备。
 * @param {Array<object>} devices 设备列表
 * @param {{ status?: 'all'|'online'|'offline', keyword?: string }} options
 * @returns {Array<object>} 筛选后的设备
 */
function filterDevices(devices, options = {}) {
  const status = options.status || 'all';
  const keyword = String(options.keyword || '').trim().toLowerCase();

  return devices.filter((device) => {
    const matchStatus = status === 'all' || device.status === status;
    if (!matchStatus) return false;
    if (!keyword) return true;

    return [device.name, device.model, device.sn, device.region]
      .some((field) => String(field || '').toLowerCase().includes(keyword));
  });
}

/**
 * 统计当前关键字下各状态的数量（状态筛选按钮上的数字）。
 * @param {Array<object>} devices 设备列表
 * @param {string} keyword 搜索关键字
 * @returns {{ all: number, online: number, offline: number }}
 */
function getStatusCounts(devices, keyword = '') {
  const pool = filterDevices(devices, { status: 'all', keyword });
  return {
    all: pool.length,
    online: pool.filter((device) => device.status === 'online').length,
    offline: pool.filter((device) => device.status === 'offline').length,
  };
}

if (typeof module !== 'undefined' && module.exports) {
  module.exports = { filterDevices, getStatusCounts };
}
