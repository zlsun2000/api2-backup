(function () {
  'use strict';

  const state = {
    status: 'all',
    keyword: '',
  };

  const grid = document.getElementById('device-grid');
  const emptyState = document.getElementById('empty-state');
  const emptyTitle = document.getElementById('empty-title');
  const emptyDesc = document.getElementById('empty-desc');
  const emptyReset = document.getElementById('empty-reset');
  const resultMeta = document.getElementById('result-meta');
  const pageSummary = document.getElementById('page-summary');
  const searchInput = document.getElementById('device-search');
  const filterButtons = Array.from(document.querySelectorAll('.filter-btn'));

  const ICONS = {
    aircraft:
      '<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" ' +
      'stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
      '<circle cx="12" cy="12" r="2.2"></circle>' +
      '<path d="M9.8 9.8 7 7M14.2 9.8 17 7M9.8 14.2 7 17M14.2 14.2 17 17"></path>' +
      '<circle cx="5.5" cy="5.5" r="1.7"></circle>' +
      '<circle cx="18.5" cy="5.5" r="1.7"></circle>' +
      '<circle cx="5.5" cy="18.5" r="1.7"></circle>' +
      '<circle cx="18.5" cy="18.5" r="1.7"></circle>' +
      '</svg>',
    dock:
      '<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" ' +
      'stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
      '<rect x="4.5" y="7" width="15" height="10.5" rx="2"></rect>' +
      '<path d="M9 7V5.5A1.5 1.5 0 0 1 10.5 4h3A1.5 1.5 0 0 1 15 5.5V7"></path>' +
      '<path d="M9 17.5V20M15 17.5V20M4.5 12h15"></path>' +
      '</svg>',
  };

  const ESCAPES = {
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    '"': '&quot;',
    "'": '&#39;',
  };

  function escapeHtml(value) {
    return String(value == null ? '' : value).replace(/[&<>"']/g, (ch) => ESCAPES[ch]);
  }

  function renderCard(device) {
    const isOnline = device.status === 'online';
    const icon = ICONS[device.category] || ICONS.aircraft;

    return (
      '<li class="device-card">' +
        '<div class="device-card__top">' +
          '<div class="device-identity">' +
            '<span class="device-icon" aria-hidden="true">' + icon + '</span>' +
            '<div class="device-identity__text">' +
              '<h2 class="device-name">' + escapeHtml(device.name) + '</h2>' +
              '<p class="device-model">' + escapeHtml(device.model) + '</p>' +
            '</div>' +
          '</div>' +
          '<span class="status-badge status-badge--' + (isOnline ? 'online' : 'offline') + '">' +
            '<span class="status-dot" aria-hidden="true"></span>' +
            (isOnline ? '在线' : '离线') +
          '</span>' +
        '</div>' +
        '<dl class="device-meta">' +
          '<div class="meta-item meta-item--wide">' +
            '<dt>SN</dt><dd>' + escapeHtml(device.sn) + '</dd>' +
          '</div>' +
          '<div class="meta-item">' +
            '<dt>固件版本</dt><dd>' + escapeHtml(device.firmware) + '</dd>' +
          '</div>' +
          '<div class="meta-item">' +
            '<dt>最近上报</dt><dd>' + escapeHtml(device.lastSeen) + '</dd>' +
          '</div>' +
          '<div class="meta-item meta-item--wide">' +
            '<dt>所属区域</dt><dd>' + escapeHtml(device.region) + '</dd>' +
          '</div>' +
        '</dl>' +
      '</li>'
    );
  }

  function syncFilterButtons(counts) {
    filterButtons.forEach((button) => {
      const status = button.dataset.status;
      const isActive = status === state.status;
      button.classList.toggle('is-active', isActive);
      button.setAttribute('aria-pressed', String(isActive));

      const countEl = button.querySelector('[data-count]');
      if (countEl) countEl.textContent = String(counts[status] || 0);
    });
  }

  function renderSummary() {
    const total = DEVICES.length;
    const onlineCount = DEVICES.filter((device) => device.status === 'online').length;
    pageSummary.innerHTML =
      '共 <strong>' + total + '</strong> 台设备 · ' +
      '<strong class="is-online">' + onlineCount + '</strong> 台在线';
  }

  function render() {
    const filtered = filterDevices(DEVICES, state);
    const hasFilter = state.status !== 'all' || state.keyword.trim() !== '';

    grid.innerHTML = filtered.map(renderCard).join('');
    grid.hidden = filtered.length === 0;

    syncFilterButtons(getStatusCounts(DEVICES, state.keyword));

    resultMeta.textContent = hasFilter
      ? '筛选结果 ' + filtered.length + ' 台，共 ' + DEVICES.length + ' 台设备'
      : '共 ' + DEVICES.length + ' 台设备';

    if (filtered.length === 0) {
      const hasNoDevices = DEVICES.length === 0;
      emptyTitle.textContent = hasNoDevices ? '暂无设备' : '没有符合条件的设备';
      emptyDesc.textContent = hasNoDevices
        ? '当前还没有接入任何设备，添加设备后将显示在这里。'
        : '试试切换在线状态，或调整搜索关键词。';
      emptyReset.hidden = !hasFilter;
      emptyState.hidden = false;
    } else {
      emptyState.hidden = true;
    }
  }

  filterButtons.forEach((button) => {
    button.addEventListener('click', () => {
      state.status = button.dataset.status;
      render();
    });
  });

  searchInput.addEventListener('input', () => {
    state.keyword = searchInput.value;
    render();
  });

  searchInput.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && searchInput.value) {
      event.preventDefault();
      searchInput.value = '';
      state.keyword = '';
      render();
    }
  });

  emptyReset.addEventListener('click', () => {
    state.status = 'all';
    state.keyword = '';
    searchInput.value = '';
    render();

    const allButton = filterButtons.find((button) => button.dataset.status === 'all');
    if (allButton) allButton.focus();
  });

  renderSummary();
  render();
})();
