(() => {
  'use strict';

  const $ = (id) => document.getElementById(id);
  const MIN_ZOOM = -7;
  const MAX_ZOOM = 0;

  let state = null;
  let currentDimId = null;
  let current = null;
  let dirty = false;
  let busy = false;

  let map = null;
  let tileLayer = null;
  let shapeLayer = null;
  let markerLayer = null;

  const views = {};
  let toastTimer = null;

  // ------------------------------------------------------------------ helpers

  function toLatLng(p) {
    return L.latLng(-p.z, p.x);
  }

  function fromLatLng(ll) {
    return { x: Math.round(ll.lng), z: Math.round(-ll.lat) };
  }

  function showToast(message, kind) {
    const el = $('toast');
    el.textContent = message;
    el.className = 'toast show' + (kind ? ' ' + kind : '');
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { el.className = 'toast'; }, 3600);
  }

  function showLogin(message) {
    if (map) {
      try { map.remove(); } catch (e) { /* ignore */ }
      map = null;
      tileLayer = null;
      shapeLayer = null;
      markerLayer = null;
    }
    state = null;
    currentDimId = null;
    current = null;
    dirty = false;
    busy = false;
    $('app').classList.add('hidden');
    $('login-screen').classList.remove('hidden');
    $('login-error').textContent = message || '';
    setTimeout(() => $('token-input').focus(), 30);
  }

  async function parseResponse(res) {
    let data = null;
    try { data = await res.json(); } catch (e) { /* not json */ }
    if (res.status === 401) {
      showLogin();
      const err = new Error('auth');
      err.code = 'auth';
      throw err;
    }
    if (!res.ok) {
      const err = new Error((data && data.error) || ('Ошибка сервера (' + res.status + ')'));
      err.code = res.status;
      throw err;
    }
    return data;
  }

  async function apiGet(path) {
    const res = await fetch(path, { credentials: 'same-origin', cache: 'no-store' });
    return parseResponse(res);
  }

  async function apiPost(path, body) {
    const res = await fetch(path, {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body || {})
    });
    return parseResponse(res);
  }

  // ------------------------------------------------------------------ login

  async function onLoginSubmit(event) {
    event.preventDefault();
    const token = $('token-input').value.trim();
    const errorEl = $('login-error');
    errorEl.textContent = '';
    if (!token) {
      errorEl.textContent = 'Введи токен';
      return;
    }
    const btn = $('login-btn');
    btn.disabled = true;
    try {
      const res = await fetch('/api/login', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ token })
      });
      let data = {};
      try { data = await res.json(); } catch (e) { /* ignore */ }
      if (!res.ok) {
        throw new Error(data.error || 'Не удалось войти');
      }
      $('token-input').value = '';
      const st = await apiGet('/api/state');
      onState(st);
    } catch (err) {
      if (err.code !== 'auth') {
        errorEl.textContent = err.message || 'Ошибка входа';
      }
    } finally {
      btn.disabled = false;
    }
  }

  // ------------------------------------------------------------------ state / dimensions

  function onState(data) {
    state = data;
    $('login-screen').classList.add('hidden');
    $('app').classList.remove('hidden');

    if (!map) {
      initMap();
    }

    const select = $('dimension-select');
    select.innerHTML = '';
    for (const dim of state.dimensions) {
      const opt = document.createElement('option');
      opt.value = dim.id;
      opt.textContent = dim.name;
      select.appendChild(opt);
    }

    if (!state.dimensions.length) {
      showToast('На сервере нет доступных измерений', 'error');
      return;
    }

    let initialDim = localStorage.getItem('fb_dim');
    if (!state.dimensions.some((d) => d.id === initialDim)) {
      initialDim = state.dimensions[0].id;
    }
    selectDimension(initialDim, true);
  }

  function findDim(id) {
    return state ? state.dimensions.find((d) => d.id === id) : null;
  }

  function selectDimension(id, initial) {
    const dim = findDim(id);
    if (!dim) return;

    if (!initial) {
      if (dirty) {
        const ok = confirm('В текущем измерении есть несохранённые изменения. Они будут потеряны. Переключить измерение?');
        if (!ok) {
          $('dimension-select').value = currentDimId;
          return;
        }
      }
      if (currentDimId && map) {
        views[currentDimId] = { center: map.getCenter(), zoom: map.getZoom() };
      }
    }

    currentDimId = id;
    localStorage.setItem('fb_dim', id);
    $('dimension-select').value = id;

    current = {
      id: dim.id,
      name: dim.name,
      seed: dim.seed,
      spawnX: dim.spawnX,
      spawnZ: dim.spawnZ,
      enabled: !!dim.barrier.enabled,
      points: (dim.barrier.points || []).map((p) => ({ x: p[0], z: p[1] }))
    };
    dirty = false;

    $('world-info').textContent = `Мир: ${dim.id} · Карта по реальным чанкам`;

    addTileLayer();
    applyView(dim);
    renderShape();
    updateUi();
  }

  // ------------------------------------------------------------------ map

  function initMap() {
    map = L.map('map', {
      crs: L.CRS.Simple,
      minZoom: MIN_ZOOM,
      maxZoom: MAX_ZOOM,
      zoomSnap: 1,
      zoomDelta: 1,
      wheelPxPerZoomLevel: 90,
      attributionControl: false,
      doubleClickZoom: false,
      zoomControl: true,
      preferCanvas: false
    });
    map.setView([0, 0], -3);

    map.on('click', (e) => {
      if (!current || busy) return;
      const p = fromLatLng(e.latlng);
      current.points.push(p);
      dirty = true;
      renderShape();
      updateUi();
    });

    map.on('mousemove', (e) => {
      const p = fromLatLng(e.latlng);
      $('coords-text').textContent = `X: ${p.x}, Z: ${p.z}`;
    });

    map.on('moveend', () => {
      if (currentDimId) {
        views[currentDimId] = { center: map.getCenter(), zoom: map.getZoom() };
      }
    });
  }

  const MapTiles = L.GridLayer.extend({
    createTile: function (coords) {
      const img = document.createElement('img');
      img.alt = '';
      img.draggable = false;
      const bpp = 1 << (-coords.z);
      const dim = current ? current.id : '';
      const version = state && state.tileVersion ? state.tileVersion : '0';
      img.src = `/api/map/tile/${encodeURIComponent(dim)}/${bpp}/${coords.x}/${coords.y}.png?v=${encodeURIComponent(version)}`;
      img.addEventListener('error', () => {
        img.classList.add('tile-error');
      });
      return img;
    }
  });

  function addTileLayer() {
    if (tileLayer) {
      map.removeLayer(tileLayer);
      tileLayer = null;
    }
    tileLayer = new MapTiles({
      minZoom: MIN_ZOOM,
      maxZoom: MAX_ZOOM,
      tileSize: 256,
      noWrap: true,
      updateWhenIdle: true,
      updateWhenZooming: false,
      keepBuffer: 2
    });
    tileLayer.addTo(map);
  }

  function applyView(dim) {
    if (!map) return;
    const saved = views[dim.id];
    if (saved) {
      map.setView(saved.center, saved.zoom, { animate: false });
      return;
    }
    const points = current ? current.points : [];
    if (points.length >= 2) {
      const bounds = L.latLngBounds(points.map(toLatLng));
      map.fitBounds(bounds, { padding: [70, 70], maxZoom: MAX_ZOOM, animate: false });
    } else {
      const center = toLatLng({ x: dim.spawnX, z: dim.spawnZ });
      map.setView(center, -3, { animate: false });
    }
  }

  // ------------------------------------------------------------------ drawing

  function renderShape() {
    if (!map) return;
    if (shapeLayer) {
      map.removeLayer(shapeLayer);
      shapeLayer = null;
    }
    if (markerLayer) {
      map.removeLayer(markerLayer);
      markerLayer = null;
    }
    if (!current) return;

    const latlngs = current.points.map(toLatLng);
    const color = current.enabled ? '#ff7043' : '#9aa7b8';
    const dash = current.enabled ? null : '7 6';

    shapeLayer = L.layerGroup().addTo(map);

    if (latlngs.length >= 3) {
      L.polygon(latlngs, {
        stroke: false,
        fillColor: color,
        fillOpacity: 0.07,
        interactive: false
      }).addTo(shapeLayer);
      L.polyline(latlngs.concat([latlngs[0]]), {
        color,
        weight: 2.5,
        opacity: 0.95,
        dashArray: dash,
        interactive: false,
        lineJoin: 'round'
      }).addTo(shapeLayer);
    } else if (latlngs.length === 2) {
      L.polyline(latlngs, {
        color,
        weight: 2.5,
        opacity: 0.95,
        dashArray: dash,
        interactive: false
      }).addTo(shapeLayer);
    }

    markerLayer = L.layerGroup().addTo(map);
    current.points.forEach((p, index) => {
      const marker = L.marker(toLatLng(p), {
        draggable: true,
        keyboard: false,
        icon: L.divIcon({
          className: 'point-marker',
          html: `<span>${index + 1}</span>`,
          iconSize: [26, 26],
          iconAnchor: [13, 13]
        })
      });
      marker.on('click', (e) => {
        if (e && e.originalEvent) L.DomEvent.stopPropagation(e.originalEvent);
      });
      marker.on('dragend', (e) => {
        if (busy) {
          renderShape();
          return;
        }
        const moved = fromLatLng(e.target.getLatLng());
        current.points[index] = moved;
        dirty = true;
        renderShape();
        updateUi();
      });
      marker.addTo(markerLayer);
    });
  }

  // ------------------------------------------------------------------ UI state

  function updateUi() {
    if (!current) return;
    const n = current.points.length;
    $('points-text').textContent = `Точек: ${n}`;
    $('enabled-toggle').checked = !!current.enabled;
    $('undo-btn').disabled = busy || n === 0;
    $('clear-btn').disabled = busy;
    $('save-btn').disabled = busy || !dirty;
    $('dimension-select').disabled = busy;

    let status;
    let dotClass = 'dot';
    if (dirty) {
      status = 'Есть несохранённые изменения';
      dotClass = 'dot dirty';
    } else if (current.enabled) {
      if (n >= 3) {
        status = 'Граница активна';
        dotClass = 'dot active';
      } else {
        status = 'Граница включена, но нужно минимум 3 точки';
      }
    } else if (n > 0) {
      status = 'Граница выключена (точки сохранятся, но игроков не ограничивают)';
    } else {
      status = 'Граница не задана';
    }
    $('status-text').textContent = status;
    $('dirty-dot').className = dotClass;
  }

  function setBusy(value) {
    busy = value;
    updateUi();
  }

  function toggleEnabled() {
    if (!current) return;
    current.enabled = $('enabled-toggle').checked;
    if (current.enabled && current.points.length < 3) {
      showToast('Для включённой границы нужно минимум 3 точки', 'error');
    }
    dirty = true;
    renderShape();
    updateUi();
  }

  function undoPoint() {
    if (!current || busy || current.points.length === 0) return;
    current.points.pop();
    dirty = true;
    renderShape();
    updateUi();
  }

  async function saveBarrier() {
    if (!current || busy) return;
    if (current.enabled && current.points.length < 3) {
      showToast('Для включённой границы нужно минимум 3 точки', 'error');
      return;
    }
    setBusy(true);
    try {
      const data = await apiPost('/api/barrier', {
        dimension: current.id,
        enabled: current.enabled,
        points: current.points.map((p) => [p.x, p.z])
      });
      current.enabled = !!data.barrier.enabled;
      current.points = (data.barrier.points || []).map((p) => ({ x: p[0], z: p[1] }));
      const dim = findDim(current.id);
      if (dim) dim.barrier = data.barrier;
      dirty = false;
      renderShape();
      showToast(current.enabled ? 'Граница сохранена и включена' : 'Точки сохранены (граница выключена)', 'success');
    } catch (err) {
      if (err.code !== 'auth') showToast(err.message || 'Не удалось сохранить', 'error');
    } finally {
      setBusy(false);
    }
  }

  async function clearBarrier() {
    if (!current || busy) return;
    const ok = confirm(`Очистить границу в измерении «${current.name}»? Это сразу применится на сервере.`);
    if (!ok) return;
    setBusy(true);
    try {
      const data = await apiPost('/api/clear', { dimension: current.id });
      current.points = [];
      current.enabled = false;
      const dim = findDim(current.id);
      if (dim) dim.barrier = data.barrier;
      dirty = false;
      renderShape();
      showToast('Граница очищена', 'success');
    } catch (err) {
      if (err.code !== 'auth') showToast(err.message || 'Не удалось очистить', 'error');
    } finally {
      setBusy(false);
    }
  }

  async function logout() {
    try {
      await apiPost('/api/logout', {});
    } catch (e) { /* ignore */ }
    views && Object.keys(views).forEach((k) => delete views[k]);
    showLogin();
  }

  // ------------------------------------------------------------------ wiring

  function bindUi() {
    $('login-form').addEventListener('submit', onLoginSubmit);
    $('dimension-select').addEventListener('change', (e) => selectDimension(e.target.value, false));
    $('enabled-toggle').addEventListener('change', toggleEnabled);
    $('undo-btn').addEventListener('click', undoPoint);
    $('save-btn').addEventListener('click', saveBarrier);
    $('clear-btn').addEventListener('click', clearBarrier);
    $('logout-btn').addEventListener('click', logout);

    window.addEventListener('beforeunload', (e) => {
      if (dirty) {
        e.preventDefault();
        e.returnValue = '';
      }
    });
  }

  async function boot() {
    bindUi();
    try {
      const data = await apiGet('/api/state');
      onState(data);
    } catch (err) {
      if (err.code !== 'auth') {
        showLogin(err.message || 'Не удалось связаться с сервером');
      }
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
