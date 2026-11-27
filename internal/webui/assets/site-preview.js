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

function previewDetails(json, link) {
  const normalize = s => s.trim().toLowerCase().replace(/\/$/, '');
  const redundant = new Set(['', 'website', link.href, new URL(link.href).hostname, link.repo || ''].map(normalize));
  if (link.id) for (const s of ['YouTube', link.id, `Watch ${link.id}`, `Watch ${link.id} on YouTube`]) redundant.add(normalize(s));
  function text(value, limit) {
    if (typeof value !== 'string') return '';
    const s = value.trim().slice(0, limit), key = normalize(s);
    // A canonical URL (including a different host/path) is still only an address.
    if (redundant.has(key) || /^(?:https?:\/\/|\/\/|(?:[\w-]+\.)+[\w-]+(?=[:/?#]|$))\S*$/i.test(s)) return '';
    redundant.add(key);
    return s;
  }
  const title = text(json.title, 512), description = text(json.description, 2048);
  let image;
  if (!link.id && json.image) {
    try { image = sitePreviewImage(json.image); } catch { /* The text is independent of the image. */ }
  }
  return {title, description, image};
}

// The server admits only one metadata read per device. The anonymous CDN has
// a separate lane so a slow title never blocks its image (or vice versa).
function previewLane(kind) {
  const waiting = new Set();
  let busy = false;
  async function drain() {
    if (busy) return;
    busy = true;
    try {
      for (const card of waiting) {
        waiting.delete(card);
        if (card.eligible()) await card.load(kind, card.visit.signal);
      }
    } finally { busy = false; }
  }
  return {add(card) { waiting.add(card); void drain(); }, remove(card) { waiting.delete(card); }};
}

class FerryLinkPreview extends HTMLElement {
  static metadata = previewLane('metadata');
  static thumbnail = previewLane('thumbnail');
  static owners = new WeakMap();
  static cache = new Map(); // Session only: at most 48 bounded results (including misses), never object URLs or DOM.
  static root = null;
  static observer;

  static forget(id) {
    for (const [key, entry] of this.cache) if (entry.id === id) this.cache.delete(key);
  }
  static reset() { this.setActiveView(null); this.cache.clear(); }
  static setActiveView(root) {
    if (root === this.root) return;
    this.observer?.disconnect();
    for (const card of this.root?.querySelectorAll('ferry-link-preview') || []) card.release();
    this.root = root;
    if (!root) return;
    this.observer = new IntersectionObserver((entries, observer) => {
      if (observer !== this.observer || root !== this.root) return;
      for (const {target, intersectionRatio} of entries) {
        const card = this.owners.get(target);
        if (!card) continue;
        if (intersectionRatio >= 0.001 && !document.hidden) card.enter();
        else card.leave();
      }
    }, {threshold: 0.001});
    for (const card of root.querySelectorAll('ferry-link-preview')) card.observe();
  }

  static forLink(anchor, link, message, requestPreview) {
    const card = document.createElement('ferry-link-preview');
    card.className = 'link-preview';
    card.dataset.provider = link.provider || 'website';
    Object.assign(card, {anchor, link, requestPreview, messageID: message.id,
      key: JSON.stringify([message.id, editVersion(message), link.href])});
    return card;
  }
  observe() {
    if (FerryLinkPreview.root?.contains(this)) {
      FerryLinkPreview.owners.set(this.anchor, this);
      FerryLinkPreview.observer.observe(this.anchor); // The panel itself has no layout until there's useful content.
    }
  }
  connectedCallback() { this.observe(); }
  disconnectedCallback() {
    FerryLinkPreview.observer?.unobserve(this.anchor);
    FerryLinkPreview.owners.delete(this.anchor);
    this.release();
  }
  eligible() {
    if (!this.visit || document.hidden || !FerryLinkPreview.root?.contains(this)) return false;
    // The queue may have waited across a layout/scroll before the next observer delivery.
    return [...this.anchor.getClientRects()].some(r => r.width && r.height && r.bottom > 0 && r.top < innerHeight && r.right > 0 && r.left < innerWidth);
  }
  enter() {
    if (this.visit) return;
    this.visit = new AbortController();
    if (!this.didMetadata) FerryLinkPreview.metadata.add(this);
    if (this.link.id && !this.didThumbnail) FerryLinkPreview.thumbnail.add(this);
  }
  leave() {
    FerryLinkPreview.metadata.remove(this);
    FerryLinkPreview.thumbnail.remove(this);
    this.visit?.abort(); this.visit = null;
  }
  release() {
    this.stopPlayer?.();
    this.leave(); this.replaceChildren();
    if (this.objectURL) URL.revokeObjectURL(this.objectURL);
    this.objectURL = null;
    this.didMetadata = this.didThumbnail = false;
  }

  async read(kind, signal) {
    if (kind === 'thumbnail') {
      // Deliberately not authenticatedFetch. No Ferry headers, cookies, referrer, redirects or disk cache.
      const res = await fetch(`https://i.ytimg.com/vi/${this.link.id}/hqdefault.jpg`, {
        mode: 'cors', credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer', cache: 'no-store', signal,
      });
      return {image: await thumbnailJPEG(res)};
    }
    const res = await this.requestPreview(this.link.href, signal);
    if (!res.ok || res.headers.get('Content-Type')?.split(';')[0].trim() !== 'application/json') throw new Error('No metadata');
    return previewDetails(JSON.parse(await (await boundedPreviewBlob(res, 384 * 1024)).text()), this.link);
  }

  async load(kind, visit) {
    const request = new AbortController(), signal = request.signal, abort = () => request.abort();
    visit.addEventListener('abort', abort, {once: true});
    const timer = setTimeout(abort, 15000);
    try {
      const cache = FerryLinkPreview.cache;
      let entry = cache.get(this.key);
      if (!entry) {
        if (cache.size >= 48) cache.delete(cache.keys().next().value);
        cache.set(this.key, entry = {id: this.messageID});
      }
      const done = kind === 'metadata' ? 'didMetadata' : 'didThumbnail';
      const lookup = async () => {
        if (!this.eligible() || signal.aborted) return;
        // Record an attempt before dispatch, including failure or cancellation. Don't
        // keep retrying private or unavailable pages on scroll, navigation or repaint.
        entry[kind] = null;
        this[done] = true;
        const result = await this.read(kind, signal);
        signal.throwIfAborted();
        entry[kind] = result;
      };
      if (!(kind in entry)) {
        // On secure origins also coordinate tabs sharing the same device token.
        if (kind === 'metadata' && navigator.locks) await navigator.locks.request('ferry.link-preview', {signal}, lookup);
        else await lookup();
      }
      signal.throwIfAborted();
      const data = entry[kind];
      if (!data) return;
      this[done] = true;
      if (data.title) {
        const title = document.createElement('strong');
        if (this.link.id) {
          const original = webAnchor(this.link.href, data.title);
          original.title = 'Open original video on YouTube';
          title.append(original);
        } else title.textContent = data.title;
        this.prepend(title);
      }
      if (data.description) {
        const description = document.createElement('span');
        description.textContent = data.description;
        this.append(description);
      }
      if (data.image) await this.showImage(data, signal);
    } catch { abort(); /* Cancel any unread body. The original link remains usable. */ }
    finally { clearTimeout(timer); visit.removeEventListener('abort', abort); }
  }

  async showImage(data, signal) {
    const image = document.createElement('img'), url = URL.createObjectURL(data.image);
    const cancel = () => image.removeAttribute('src');
    signal.addEventListener('abort', cancel, {once: true});
    try {
      image.src = url;
      await image.decode();
      signal.throwIfAborted();
      image.className = 'link-thumbnail';
      image.alt = this.link.id ? 'YouTube video thumbnail' : 'Site preview image';
      if (this.link.id) {
        const play = document.createElement('button');
        play.type = 'button'; play.className = 'youtube-play';
        play.title = 'Play inline on YouTube'; play.setAttribute('aria-label', play.title);
        play.append(image);
        play.addEventListener('click', event => {
          if (event.isTrusted && !document.hidden && FerryLinkPreview.root?.contains(play)) this.playVideo(play);
        });
        // Metadata and thumbnail finish independently, in either order.
        this.insertBefore(play, this.querySelector('span'));
      } else this.append(image);
      this.objectURL = url;
    } catch {
      URL.revokeObjectURL(url);
      if (!signal.aborted) delete data.image; // Bad raster: keep any useful text.
    } finally { signal.removeEventListener('abort', cancel); }
  }

  playVideo(button) {
    // Only reached from a thumbnail gesture. Never embed a publisher-supplied
    // URL/HTML, original query or Ferry credentials. Limit the referrer
    // exception (YouTube requires a client identity) to this frame's origin-only request.
    const frame = document.createElement('iframe');
    frame.className = 'youtube-player'; frame.title = 'YouTube video player';
    frame.sandbox = 'allow-scripts allow-same-origin';
    frame.allow = 'autoplay; fullscreen';
    frame.referrerPolicy = 'strict-origin';
    frame.src = `https://www.youtube-nocookie.com/embed/${this.link.id}?autoplay=1&playsinline=1`;
    button.replaceWith(frame);
    this.classList.add('is-playing');
    frame.focus({preventScroll: true});

    // Observe the player, not the original URL: in a long message these can
    // be several screens apart. Returning never re-creates the browsing context.
    const observer = new IntersectionObserver(entries => {
      if (entries.some(entry => !entry.isIntersecting) && this.stopPlayer === stop) stop();
    });
    const stop = () => {
      observer.disconnect(); frame.replaceWith(button); this.classList.remove('is-playing'); this.stopPlayer = null;
    };
    this.stopPlayer = stop;
    observer.observe(frame);
  }
}
customElements.define('ferry-link-preview', FerryLinkPreview);
