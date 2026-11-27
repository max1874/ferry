// No network discovery. Only validated identifiers, never the original URL or
// its tracking parameters, go into an outbound link or thumbnail request.
function firstSupportedLink(text) {
  for (const token of text.split(/\s+/)) {
    if (/[\\\x00-\x1f\x7f]/.test(token)) continue;
    // Inspect the literal authority and path: URL normalization would erase
    // dot segments, backslashes and empty userinfo before we could reject them.
    const parts = /^https:\/\/([^/?#]+)(\/[^?#]*)(?:\?([^#]*))?(?:#.*)?$/i.exec(token);
    if (!parts) continue;
    const host = parts[1].toLowerCase().replace(/:443$/, "");
    const path = parts[2];
    if (host === "github.com") {
      const match = /^\/([a-z0-9](?:[a-z0-9-]{0,37}[a-z0-9])?)\/([a-z0-9._-]{1,100})\/?$/i.exec(path);
      if (!match || match[2] === "." || match[2] === "..") continue;
      const repo = `${match[1]}/${match[2]}`;
      return {provider: "github", label: "GitHub repository", title: repo, href: `https://github.com/${repo}`};
    }

    let id;
    if (host === "youtu.be") {
      id = path.slice(1);
    } else if (["youtube.com", "www.youtube.com", "m.youtube.com"].includes(host)) {
      if (path === "/watch") {
        const ids = (parts[3] || "").split("&").filter(param => param.startsWith("v="));
        if (ids.length === 1) id = ids[0].slice(2);
      } else if (path.startsWith("/shorts/")) {
        id = path.slice("/shorts/".length);
      }
    }
    if (id && /^[A-Za-z0-9_-]{11}$/.test(id)) {
      return {provider: "youtube", label: "YouTube video", title: `Watch ${id} on YouTube`, href: `https://www.youtube.com/watch?v=${id}`, id};
    }
  }
  return null;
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
  static forText(text) {
    const link = firstSupportedLink(text);
    if (!link) return null;
    const card = document.createElement("ferry-link-preview");
    card.className = "link-preview";
    card.dataset.provider = link.provider;
    const label = document.createElement("strong");
    label.textContent = link.label;
    const anchor = document.createElement("a");
    anchor.textContent = link.title;
    anchor.href = link.href;
    anchor.target = "_blank";
    anchor.rel = "noopener noreferrer";
    card.append(label, anchor);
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
