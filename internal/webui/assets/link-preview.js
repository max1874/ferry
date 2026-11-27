// Bound parser work and generated UI independently. Excess text stays verbatim,
// never a truncated link. The server accepts text messages up to 64 KiB.
const MAX_LINK_TEXT = 64 * 1024;
const MAX_LINK_TOKEN = 4096;
const MAX_INLINE_LINKS = 64;
const MAX_LINK_CARDS = 3;

// Only literal, validated HTTPS provider identifiers get special treatment.
// Using URL.pathname here would silently normalize away dot segments.
function providerLink(authority, path, query) {
  const host = authority.toLowerCase().replace(/:443$/, "");
  if (host === "github.com") {
    const match = /^\/([a-z0-9](?:[a-z0-9-]{0,37}[a-z0-9])?)\/([a-z0-9._-]{1,100})\/?$/i.exec(path);
    if (!match || match[2] === "." || match[2] === "..") return null;
    const repo = `${match[1]}/${match[2]}`;
    return {provider: "github", label: "GitHub repository", title: repo, href: `https://github.com/${repo}`};
  }

  let id;
  if (host === "youtu.be") {
    id = path.slice(1);
  } else if (["youtube.com", "www.youtube.com", "m.youtube.com"].includes(host)) {
    if (path === "/watch") {
      const ids = query.split("&").filter(param => param.startsWith("v="));
      if (ids.length === 1) id = ids[0].slice(2);
    } else if (path.startsWith("/shorts/")) {
      id = path.slice("/shorts/".length);
    }
  }
  if (id && /^[A-Za-z0-9_-]{11}$/.test(id)) {
    return {provider: "youtube", label: "YouTube video", title: `Watch ${id} on YouTube`, href: `https://www.youtube.com/watch?v=${id}`, id};
  }
  return null;
}

function describeWebLink(raw) {
  // Reject browser fixups (missing authority, backslashes, even empty userinfo),
  // markup and directional controls rather than making a misleading address.
  if (/[\\<>"\x00-\x20\x7f-\x9f\u202a-\u202e\u2066-\u2069]/.test(raw)) return null;
  const parts = /^https?:\/\/([^/?#@%]+)(\/[^?#]*)?(?:\?([^#]*))?(?:#.*)?$/i.exec(raw);
  if (!parts) return null;
  let url;
  try { url = new URL(raw); } catch { return null; }
  if (!url.hostname || url.hostname.length > 253 || url.username || url.password) return null;
  if (url.protocol === "https:") {
    const special = providerLink(parts[1], parts[2] || "", parts[3] || "");
    if (special) return special;
  }
  // Only offer the server lookup for ordinary DNS names on standard ports. The
  // server, not this UI hint, must verify DNS and the actual destination.
  const domain = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?$/i.test(url.hostname);
  const local = /\.(?:local|localhost|localdomain|localnet|lan|internal|intranet|corp|home|private|arpa|test|example|invalid|alt|onion)$/i.test(url.hostname);
  return {href: url.href, siteToken: domain && !local && !url.port ? raw : null};
}

const LINK_WRAPPERS = new Map([["(", ")"], ["[", "]"], ["{", "}"], ["<", ">"], ['"', '"'], ["'", "'"], ["“", "”"], ["‘", "’"]]);

function messageLinks(text) {
  const links = [];
  if (text.length > MAX_LINK_TEXT) return links;
  for (const match of text.matchAll(/\S+/g)) {
    const word = match[0];
    if (word.length > MAX_LINK_TOKEN) continue;
    let start = 0, end = word.length;
    while (LINK_WRAPPERS.has(word[start])) start++;
    if (!/^https?:\/\//i.test(word.slice(start))) continue;
    // Peel prose outside a wrapped URL; keep balanced brackets inside a path
    // or IPv6 host. Don't strip a literal dot segment and promote it to a repo.
    while (end > start && ".,;!?".includes(word[end - 1])) end--;
    if (word[end - 1] === "/" && word[end] === ".") end = word.length;
    for (let i = start - 1; i >= 0 && word[end - 1] === LINK_WRAPPERS.get(word[i]); i--) end--;
    const link = describeWebLink(word.slice(start, end));
    if (!link) continue;
    links.push({...link, start: match.index + start, end: match.index + end});
    if (links.length === MAX_INLINE_LINKS) break;
  }
  return links;
}

function webAnchor(href, caption) {
  const anchor = document.createElement("a");
  anchor.textContent = caption;
  anchor.href = href;
  anchor.target = "_blank";
  anchor.rel = "noopener noreferrer";
  return anchor;
}

function renderMessageLinks(body, raw, cardsEnabled, requestPreview) {
  for (const old of body.querySelectorAll('ferry-link-preview')) old.remove();
  const links = messageLinks(raw);
  const cards = new Map();
  if (cardsEnabled) {
    // Keep specialized cards even if several ordinary URLs precede the video/repo.
    for (const link of [...links.filter(l => l.provider), ...links.filter(l => l.siteToken)]) {
      if (!cards.has(link.href)) cards.set(link.href, link);
      if (cards.size === MAX_LINK_CARDS) break;
    }
  }
  const nodes = [];
  let at = 0;
  for (const link of links) {
    const {start, end, href} = link;
    nodes.push(raw.slice(at, start), webAnchor(href, raw.slice(start, end)));
    if (cards.get(href) === link) {
      if (link.provider) body.append(FerryLinkPreview.forLink(link));
      else nodes.push(FerrySitePreview.control(link, requestPreview));
    }
    at = end;
  }
  body.querySelector('.message-text').replaceChildren(...nodes, raw.slice(at));
}

// Content-Length is optional. Bound the bytes actually delivered, including
// chunked or compressed responses, before asking an image decoder to read them.
async function boundedPreviewBlob(response, max) {
  if (!response.body || Number(response.headers.get('Content-Length')) > max) throw new Error('Preview too large or missing.');
  const reader = response.body.getReader();
  const chunks = [];
  let bytes = 0;
  try {
    for (;;) {
      const {done, value} = await reader.read();
      if (done) break;
      bytes += value.byteLength;
      if (bytes > max) { await reader.cancel(); throw new Error('Preview is too large'); }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  return new Blob(chunks, {type: response.headers.get('Content-Type') || ''});
}

async function thumbnailJPEG(response) {
  const type = response.headers.get('Content-Type')?.split(';')[0].trim().toLowerCase();
  if (!response.ok || type !== 'image/jpeg') throw new Error('Not a thumbnail JPEG');
  const blob = await boundedPreviewBlob(response, 512 * 1024);
  const magic = new Uint8Array(await blob.slice(0, 3).arrayBuffer());
  if (magic[0] !== 0xff || magic[1] !== 0xd8 || magic[2] !== 0xff) throw new Error("Invalid JPEG");
  return blob;
}

const THUMBNAIL_NOTICE = "Loading shares your IP address and this video ID with YouTube (i.ytimg.com).";

class FerryLinkPreview extends HTMLElement {
  static mode = "hidden";
  static observer;
  static activeRoot = null;

  static isActive(card) { return !document.hidden && card.isConnected && this.activeRoot?.contains(card); }

  static setActiveView(root, mode) {
    if (this.mode === mode && root === this.activeRoot) return;
    const previous = this.activeRoot;
    this.activeRoot = root;
    this.mode = mode;
    this.observer?.disconnect();
    this.observer = null;
    if (previous && previous !== root) {
      for (const site of previous.querySelectorAll('ferry-site-preview')) site.release();
      for (const card of previous.querySelectorAll('ferry-link-preview')) card.releaseThumbnail();
    }
    if (!root) return;
    if (mode === "auto") {
      // No look-ahead margin for external requests. Ignore queued notifications
      // from an earlier view and never re-arm a failed card without a click.
      this.observer = new IntersectionObserver((entries, observer) => {
        if (observer !== this.observer || document.hidden) return;
        for (const {target, intersectionRatio} of entries) {
          if (intersectionRatio >= 0.001 && !target.failed) target.loadThumbnail();
        }
      }, {threshold: 0.001});
    }
    for (const card of root.querySelectorAll('ferry-link-preview[data-provider="youtube"]')) {
      if (mode === "auto") card.observeThumbnail();
      else card.releaseThumbnail();
    }
  }

  static forLink(link) {
    const card = document.createElement("ferry-link-preview");
    card.className = "link-preview";
    card.dataset.provider = link.provider;
    const label = document.createElement("strong");
    label.textContent = link.label;
    card.append(label, webAnchor(link.href, link.title));
    if (link.provider === "youtube") card.addThumbnailControl(link.id);
    return card;
  }

  addThumbnailControl(id) {
    this.videoID = id;
    this.note = document.createElement("small");
    this.note.setAttribute("role", "status");
    this.note.textContent = THUMBNAIL_NOTICE;
    this.button = document.createElement("button");
    this.button.type = "button";
    this.button.className = "secondary";
    this.button.textContent = "Load thumbnail";
    this.button.addEventListener("click", () => this.loadThumbnail());
    this.append(this.note, this.button);
  }

  observeThumbnail() {
    if (this.videoID && FerryLinkPreview.isActive(this) && !this.failed && !this.request && !this.objectURL) FerryLinkPreview.observer?.observe(this);
  }

  connectedCallback() { this.observeThumbnail(); }

  async loadThumbnail() {
    if (!FerryLinkPreview.isActive(this) || this.request || this.objectURL) return;
    FerryLinkPreview.observer?.unobserve(this);
    this.failed = false;
    const request = new AbortController();
    this.request = request;
    this.button.disabled = true;
    this.note.textContent = THUMBNAIL_NOTICE;
    this.button.textContent = "Loading…";
    const fail = () => {
      if (this.request !== request) return;
      this.releaseThumbnail();
      this.failed = true;
      this.note.textContent = "Thumbnail unavailable. You can still open the video on YouTube.";
      this.button.textContent = "Retry thumbnail";
    };
    const timer = setTimeout(fail, 15000);
    try {
      // Deliberately not authenticatedFetch: no Ferry headers, cookies, referrer,
      // redirect following, or disk cache. An unsupported CDN/CORS response fails closed.
      const response = await fetch(`https://i.ytimg.com/vi/${this.videoID}/hqdefault.jpg`, {
        mode: "cors", credentials: "omit", redirect: "error", referrerPolicy: "no-referrer", cache: "no-store", signal: request.signal,
      });
      const blob = await thumbnailJPEG(response);
      if (this.request !== request) return;
      this.objectURL = URL.createObjectURL(blob);
      const image = this.image = document.createElement("img");
      image.className = "link-thumbnail";
      image.alt = "YouTube video thumbnail";
      image.src = this.objectURL;
      await image.decode();
      if (this.request !== request) return;
      this.append(image);
      this.note.hidden = this.button.hidden = true;
    } catch {
      fail();
    } finally {
      clearTimeout(timer);
      if (this.request === request) this.request = null;
    }
  }

  releaseThumbnail() {
    if (!this.request && !this.objectURL) return;
    this.request?.abort();
    this.request = null;
    if (this.image) {
      this.image.removeAttribute("src");
      this.image.remove();
      this.image = null;
    }
    if (this.objectURL) URL.revokeObjectURL(this.objectURL);
    this.objectURL = "";
    this.note.hidden = this.button.hidden = this.button.disabled = false;
    this.note.textContent = THUMBNAIL_NOTICE;
    this.button.textContent = "Load thumbnail";
  }

  // Recall, timeline reset, or replacing the card must release both a pending
  // request and an already decoded blob; a stale callback cannot restore either.
  disconnectedCallback() {
    FerryLinkPreview.observer?.unobserve(this);
    this.releaseThumbnail();
  }
}
customElements.define("ferry-link-preview", FerryLinkPreview);
