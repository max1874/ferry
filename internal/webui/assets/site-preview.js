// Shared by local profile photos and server-supplied site previews. Inspect the
// encoded dimensions before decoding: a small file can describe a huge bitmap.
function rasterHeader(b) {
  const word = i => b[i] * 256 + b[i + 1];
  if (b.length >= 24 && [137,80,78,71,13,10,26,10,0,0,0,13,73,72,68,82].every((v,i) => b[i] === v)) {
    return {type: 'image/png', width: word(16) * 65536 + word(18), height: word(20) * 65536 + word(22)};
  }
  if (word(0) !== 0xffd8) return null;
  for (let i = 2; b[i] === 255;) {
    while (b[i] === 255) i++;
    const marker = b[i++], length = word(i);
    if (!(length >= 2) || i + length > b.length || marker === 0xda || marker === 0xd9) break;
    if ([0xc0,0xc1,0xc2].includes(marker) && length >= 8) return {type: 'image/jpeg', height: word(i + 3), width: word(i + 5)};
    i += length;
  }
  return null;
}

function sitePreviewImage({type, data}) {
  const limit = 256 * 1024;
  if (type !== 'image/jpeg' && type !== 'image/png' || typeof data !== 'string' || !data.length || data.length > 4 * Math.ceil(limit / 3)) {
    throw new Error('Invalid preview image');
  }
  const decoded = atob(data);
  if (decoded.length > limit || btoa(decoded) !== data) throw new Error('Invalid preview encoding');
  const bytes = Uint8Array.from(decoded, c => c.charCodeAt(0));
  const header = rasterHeader(bytes);
  if (header?.type !== type || !header.width || !header.height || Math.max(header.width, header.height) > 2048) {
    throw new Error('Invalid preview dimensions');
  }
  return new Blob([bytes], {type});
}

class FerrySitePreview extends HTMLElement {
  static control({siteToken, href}, requestPreview) {
    const site = document.createElement('ferry-site-preview');
    // A value-labelled button next to its link leaves .message-text.textContent
    // verbatim for Copy. Loaded metadata belongs outside the source paragraph.
    const button = site.button = document.createElement('input');
    button.type = 'button'; button.value = 'Load preview';
    button.title = `Ask your Ferry server to load a preview from ${new URL(href).host}`;
    button.addEventListener('click', () => site.load(siteToken, requestPreview));
    site.append(button);
    return site;
  }

  async load(token, requestPreview) {
    if (!FerryLinkPreview.isActive(this) || this.request || this.panel) return;
    const request = this.request = new AbortController();
    this.button.disabled = true;
    this.button.value = 'Loading…';
    const fail = () => {
      if (this.request !== request) return;
      this.release();
      this.button.value = 'Retry preview';
    };
    const timer = setTimeout(fail, 15000);
    try {
      // Only ask Ferry. Bound the actual response before JSON/base64 decoding.
      const response = await requestPreview(token, request.signal);
      if (!response.ok || response.headers.get('Content-Type')?.split(';')[0].trim() !== 'application/json') throw new Error('Preview unavailable');
      const json = JSON.parse(await (await boundedPreviewBlob(response, 384 * 1024)).text());
      if (this.request !== request) return;
      const panel = this.panel = document.createElement('div');
      panel.className = 'link-preview site-metadata';
      const url = new URL(token);
      const normalize = s => s.trim().toLowerCase().replace(/\/$/, '');
      const seen = new Set(['', 'website', token, url.href, url.host, url.host + url.pathname, url.href.split('://')[1]].map(normalize));
      for (const [value, tag, limit] of [[json.title, 'strong', 512], [json.description, 'span', 2048]]) {
        if (typeof value !== 'string' || seen.has(normalize(value))) continue;
        const el = document.createElement(tag);
        el.textContent = value.trim().slice(0, limit);
        panel.append(el);
        seen.add(normalize(value));
      }
      if (json.image != null) {
        const image = document.createElement('img');
        image.className = 'link-thumbnail'; image.alt = 'Site preview image';
        panel.append(image);
        image.src = this.objectURL = URL.createObjectURL(sitePreviewImage(json.image));
        await image.decode();
        if (this.request !== request) return;
      }
      if (!panel.childElementCount) throw new Error('No preview information');
      this.closest('.message-text').parentElement.append(panel);
      this.button.hidden = true;
    } catch {
      fail();
    } finally {
      clearTimeout(timer);
      if (this.request === request) this.request = null;
    }
  }

  release() {
    this.request?.abort(); this.request = null;
    this.panel?.querySelector('img')?.removeAttribute('src');
    this.panel?.remove(); this.panel = null;
    if (this.objectURL) URL.revokeObjectURL(this.objectURL);
    this.objectURL = '';
    this.button.hidden = this.button.disabled = false;
    this.button.value = 'Load preview';
  }
  disconnectedCallback() { this.release(); }
}
customElements.define('ferry-site-preview', FerrySitePreview);
