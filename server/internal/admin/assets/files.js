'use strict';
(() => {
  const form = document.querySelector('.file-upload');
  form?.addEventListener('submit', async event => {
    event.preventDefault();
    const file = form.elements.file.files[0];
    const status = form.querySelector('[role="status"]');
    const button = form.querySelector('button');
    if (button.disabled || !file) return;
    if (!file.size || file.size > Number(form.dataset.limit)) {
      status.textContent = file.size ? 'File exceeds the size limit.' : 'File must not be empty.';
      return;
    }
    button.disabled = true;
    status.textContent = 'Uploading…';
    try {
      const url = new URL(form.action);
      url.searchParams.set('name', file.name);
      const response = await fetch(url, {
        method: 'POST',
        headers: {'X-CSRF-Token': form.elements.csrf_token.value, 'Content-Type': file.type || 'application/octet-stream'},
        body: file,
      });
      if (!response.ok) throw new Error((await response.text()).trim() || response.statusText);
      location.assign(response.url);
    } catch (error) {
      status.textContent = error.message;
      button.disabled = false;
    }
  });
  const viewer = document.querySelector('#file-viewer');
  if (!viewer || typeof viewer.showModal !== 'function') return;
  const stage = document.querySelector('#file-stage');
  const status = document.querySelector('#file-status');
  const hint = document.querySelector('#file-hint');
  let active;
  document.querySelectorAll('.file-thumbnail img').forEach(img => {
    const label = img.parentElement.querySelector('span');
    const loaded = () => {
      label.hidden = true;
      if (img.parentElement.hasAttribute('data-thumbnail')) img.parentElement.disabled = false;
    };
    const failed = () => { img.hidden = true; label.hidden = false; };
    img.addEventListener('load', loaded);
    img.addEventListener('error', failed);
    if (img.complete) { if (img.naturalWidth) loaded(); else failed(); }
  });

  async function openPreview(link) {
    active?.abort();
    active = new AbortController();
    const {signal} = active;
    const row = link.closest('.file-row');
    const name = row.querySelector('.file-name').textContent;
    const kind = link.dataset.preview || 'Thumbnail';
    const url = link.dataset.url || link.href || link.querySelector('img').src;
    document.querySelector('#file-title').textContent = name;
    document.querySelector('#file-download').setAttribute('href', row.querySelector('.file-download').getAttribute('href'));
    status.hidden = false;
    status.classList.remove('failed');
    status.textContent = 'Loading…';
    hint.hidden = true;
    stage.replaceChildren();
    stage.scrollTo(0, 0);
    viewer.showModal();

    function ready() {
      if (signal.aborted) return;
      status.hidden = true;
      hint.hidden = !['Image', 'GLB'].includes(kind);
      hint.textContent = kind === 'Image' ? 'Click the image to switch between fit and actual size.' :
        'Drag to rotate. Scroll or pinch to zoom. Right-drag or use two fingers to pan.';
    }
    function failed() {
      if (signal.aborted) return;
      status.hidden = false;
      status.textContent = 'Cannot display this file. It may have expired or be in an unsupported format.' +
        (kind === 'GLB' ? ' A self-contained GLB 2.0 model and WebGL 2 are required.' : '');
      status.classList.add('failed');
      hint.hidden = true;
      stage.replaceChildren();
    }
    if (kind === 'Image' || kind === 'Thumbnail') {
      const img = new Image();
      img.alt = name;
      img.hidden = true;
      img.addEventListener('load', () => { img.hidden = false; ready(); }, {signal});
      img.addEventListener('error', failed, {signal});
      if (kind === 'Image') img.addEventListener('click', () => img.classList.toggle('actual-size'));
      else img.className = 'thumbnail-only';
      stage.append(img);
      img.src = url;
    } else if (kind === 'MP4') {
      const video = document.createElement('video');
      video.controls = true;
      video.playsInline = true;
      video.addEventListener('loadedmetadata', ready, {signal});
      video.addEventListener('error', failed, {signal});
      signal.addEventListener('abort', () => {
        video.pause();
        video.removeAttribute('src');
        video.load();
      });
      stage.append(video);
      video.src = url;
    } else if (kind === 'HTML') {
      const frame = document.createElement('iframe');
      frame.title = name;
      frame.setAttribute('sandbox', 'allow-scripts');
      frame.referrerPolicy = 'no-referrer';
      frame.addEventListener('load', ready, {signal});
      frame.src = url;
      stage.append(frame);
    } else if (kind === 'GLB') {
      try {
        const {showModel} = await import('./glb.js');
        signal.throwIfAborted();
        await showModel(stage, url, signal);
        ready();
      } catch {
        failed();
      }
    }
  }

  document.querySelectorAll('[data-preview], [data-thumbnail]').forEach(link => {
    link.addEventListener('click', event => {
      if (link.href && (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey)) return;
      event.preventDefault();
      openPreview(link);
    });
  });
  document.querySelector('#file-close').addEventListener('click', () => viewer.close());
  viewer.addEventListener('click', event => {
    const rect = viewer.getBoundingClientRect();
    if (event.target === viewer && (event.clientX < rect.left || event.clientX > rect.right ||
        event.clientY < rect.top || event.clientY > rect.bottom)) viewer.close();
  });
  viewer.addEventListener('close', () => {
    if (viewer.open) return;
    active?.abort();
    active = null;
    stage.replaceChildren();
  });
})();
