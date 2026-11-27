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
    return {provider: 'github', repo: `${match[1]}/${match[2]}`};
  }

  let id;
  if (host === "youtu.be") {
    id = path.slice(1);
  } else if (["youtube.com", "www.youtube.com", "m.youtube.com"].includes(host)) {
    if (path === "/watch") {
      const ids = query.split('&').filter(param => /^(?:v|%76)(?:=|$)/.test(param));
      if (ids.length === 1 && ids[0].startsWith('v=')) id = ids[0].slice(2);
    } else if (path.startsWith("/shorts/")) {
      id = path.slice("/shorts/".length);
    }
  }
  return id && /^[A-Za-z0-9_-]{11}$/.test(id) ? {provider: 'youtube', id} : null;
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
  const special = url.protocol === 'https:' && providerLink(parts[1], parts[2] || '', parts[3] || '');
  // Only offer the server lookup for DNS names on standard ports. The server,
  // not this UI hint, must verify DNS and the actual destination.
  const domain = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?$/i.test(url.hostname);
  const local = /\.(?:local|localhost|localdomain|localnet|lan|internal|intranet|corp|home|private|arpa|test|example|invalid|alt|onion)$/i.test(url.hostname);
  return {href: raw, previewable: domain && !local && !url.port, ...special};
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

function webAnchor(href, label = href) {
  const anchor = document.createElement('a');
  anchor.href = href;
  anchor.textContent = label;
  anchor.target = '_blank';
  anchor.rel = 'noopener noreferrer';
  return anchor;
}

function renderMessageLinks(body, message, preferences, requestPreview) {
  for (const old of body.querySelectorAll('ferry-link-preview')) old.remove();
  const raw = message.text, links = messageLinks(raw), cards = new Map();
  if (preferences.links === 'card') {
    const eligible = links.filter(l => l.previewable && (!l.id || preferences['auto-youtube-thumbnails']));
    // Keep specialized previews even if several ordinary URLs precede them.
    for (const link of [...eligible.filter(l => l.provider), ...eligible.filter(l => !l.provider)]) {
      if (!cards.has(link.href)) cards.set(link.href, link);
      if (cards.size === MAX_LINK_CARDS) break;
    }
  }
  body.classList.toggle('with-video-preview', [...cards.values()].some(link => link.id));
  let at = 0;
  const nodes = [], panels = [];
  for (const link of links) {
    const anchor = webAnchor(link.href);
    nodes.push(raw.slice(at, link.start), anchor);
    if (cards.get(link.href) === link) panels.push(FerryLinkPreview.forLink(anchor, link, message, requestPreview));
    at = link.end;
  }
  body.querySelector('.message-text').replaceChildren(...nodes, raw.slice(at));
  body.append(...panels);
}

// Content-Length is optional. Bound the bytes actually delivered, including
// chunked or compressed responses, before asking an image decoder to read them.
async function boundedPreviewBlob(response, max) {
  if (!response.body || Number(response.headers.get('Content-Length')) > max) {
    await response.body?.cancel(); throw new Error('Preview too large or missing.');
  }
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
  const header = rasterHeader(new Uint8Array(await blob.arrayBuffer()));
  if (header?.type !== type || !header.width || !header.height || Math.max(header.width, header.height) > 2048) throw new Error('Invalid thumbnail');
  return blob;
}
