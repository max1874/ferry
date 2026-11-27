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
  // No discovery or favicon. Keep query/fragment in the navigation target,
  // but don't repeat them (or an unbounded path) in a local site card.
  const path = url.pathname === "/" ? "" : url.pathname;
  return {provider: "website", label: "Website", title: url.host + (path.length > 80 ? path.slice(0, 79) + "…" : path), href: url.href};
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

function renderLinkedText(element, raw, links) {
  const nodes = [];
  let at = 0;
  for (const {start, end, href} of links) {
    nodes.push(raw.slice(at, start), webAnchor(href, raw.slice(start, end)));
    at = end;
  }
  element.replaceChildren(...nodes, raw.slice(at));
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
  static replaceCards(body, links) {
    for (const old of body.querySelectorAll("ferry-link-preview")) old.remove();
    const seen = new Set();
    for (const link of links) {
      if (seen.has(link.href)) continue;
      body.append(FerryLinkPreview.forLink(link));
      seen.add(link.href);
      if (seen.size === MAX_LINK_CARDS) break;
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
    this.note = document.createElement("small");
    this.note.setAttribute("role", "status");
    this.note.textContent = THUMBNAIL_NOTICE;
    this.button = document.createElement("button");
    this.button.type = "button";
    this.button.className = "secondary";
    this.button.textContent = "Load thumbnail";
    this.button.addEventListener("click", () => this.loadThumbnail(id));
    this.append(this.note, this.button);
  }

  async loadThumbnail(id) {
    if (!this.isConnected || this.request || this.objectURL) return;
    const request = new AbortController();
    this.request = request;
    this.button.disabled = true;
    this.note.textContent = THUMBNAIL_NOTICE;
    this.button.textContent = "Loading…";
    const fail = () => {
      if (this.request !== request) return;
      this.releaseThumbnail();
      this.note.textContent = "Thumbnail unavailable. You can still open the video on YouTube.";
      this.button.textContent = "Retry thumbnail";
    };
    const timer = setTimeout(fail, 15000);
    try {
      // Deliberately not authenticatedFetch: no Ferry headers, cookies, referrer,
      // redirect following, or disk cache. An unsupported CDN/CORS response fails closed.
      const response = await fetch(`https://i.ytimg.com/vi/${id}/hqdefault.jpg`, {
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
  disconnectedCallback() { this.releaseThumbnail(); }
}
customElements.define("ferry-link-preview", FerryLinkPreview);
