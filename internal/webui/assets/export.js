// The picker grants access to a parent, not permission to replace arbitrary
// files there. A shared marker identifies the archive; origin-private receipts
// identify the particular destination and the files this browser has written.
const FerryExport = (() => {
  const encoder = new TextEncoder();
  const markerName = '.ferry-export-v1';
  const blockSize = 1024 * 1024;
  const conflict = path => new Error(`Conflict at ${path}. Move the conflicting item aside or choose a different parent folder.`);
  const bytesEqual = (a, b) => a.length === b.length && a.every((byte, i) => byte === b[i]);

  async function lookup(dir, name) {
    try { return await dir.getFileHandle(name); }
    catch (error) {
      if (error.name === 'NotFoundError') return null;
      if (error.name === 'TypeMismatchError') throw conflict(name);
      throw error;
    }
  }

  async function directory(parent, name) {
    try { return await parent.getDirectoryHandle(name, {create: true}); }
    catch (error) { if (error.name === 'TypeMismatchError') throw conflict(name); throw error; }
  }

  async function archiveDirectory(parent, id, signal) {
    signal.throwIfAborted();
    // Never put one timeline inside a directory already marked as a Ferry export.
    if (await lookup(parent, markerName)) throw new Error('Choose the parent folder, not an existing Ferry export.');
    signal.throwIfAborted();
    const dir = await directory(parent, `Ferry-${id}`);
    const bytes = encoder.encode(`Ferry export v1\n${id}\n`);
    let marker = await lookup(dir, markerName);
    if (!marker) {
      for await (const _ of dir.keys()) throw conflict(dir.name);
      signal.throwIfAborted();
      marker = await dir.getFileHandle(markerName, {create: true});
      const out = await marker.createWritable({mode: 'exclusive'});
      try { await out.write(bytes); await out.close(); }
      catch (error) { await out.abort().catch(() => {}); throw error; }
    }
    const file = await marker.getFile();
    if (file.size !== bytes.length || !bytesEqual(new Uint8Array(await file.arrayBuffer()), bytes)) throw conflict(dir.name);
    return dir;
  }

  async function openJournal() {
    return new Promise((resolve, reject) => {
      const req = indexedDB.open('ferry-web-export', 1);
      req.onupgradeneeded = () => {
        req.result.createObjectStore('destinations', {keyPath: 'id', autoIncrement: true}).createIndex('archive', 'archive');
        req.result.createObjectStore('receipts');
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  }

  function transaction(db, table, mode, operation) {
    return new Promise((resolve, reject) => {
      const tx = db.transaction(table, mode, {durability: mode === 'readwrite' ? 'strict' : 'default'});
      const req = operation(tx.objectStore(table));
      tx.oncomplete = () => resolve(req.result);
      tx.onabort = () => reject(tx.error || new Error('Could not save export progress.'));
    });
  }

  async function receiptsFor(db, archive, dir) {
    const destinations = await transaction(db, 'destinations', 'readonly', s => s.index('archive').getAll(archive));
    let id;
    for (const saved of destinations) {
      if (await dir.isSameEntry(saved.dir)) { id = saved.id; break; }
    }
    if (!id) id = await transaction(db, 'destinations', 'readwrite', s => s.add({archive, dir}));
    return {
      get: path => transaction(db, 'receipts', 'readonly', s => s.get([id, path])),
      put: (path, value) => transaction(db, 'receipts', 'readwrite', s => s.put(value, [id, path])),
    };
  }

  // A bounded content fingerprint for recovering a close that committed just
  // before the tab died, and for detecting local changes before replacement.
  // Hash fixed blocks (not arbitrary fetch chunks); never buffer a whole file.
  class Fingerprint {
    constructor() { this.hashes = []; this.used = 0; }
    async add(bytes) {
      this.block ??= new Uint8Array(blockSize);
      while (bytes.length) {
        const n = Math.min(bytes.length, blockSize - this.used);
        this.block.set(bytes.subarray(0, n), this.used);
        this.used += n;
        bytes = bytes.subarray(n);
        if (this.used === blockSize) await this.flush();
      }
    }
    async flush() {
      this.hashes.push(new Uint8Array(await crypto.subtle.digest('SHA-256', this.block.subarray(0, this.used))));
      this.used = 0;
    }
    async finish() {
      if (this.used) await this.flush();
      const hashes = new Uint8Array(32 * this.hashes.length);
      this.hashes.forEach((hash, i) => hashes.set(hash, 32 * i));
      return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', hashes)), b => b.toString(16).padStart(2, '0')).join('');
    }
  }

  async function fingerprint(file, signal) {
    const proof = new Fingerprint();
    for (let pos = 0; pos < file.size; pos += blockSize) {
      signal.throwIfAborted();
      await proof.add(new Uint8Array(await file.slice(pos, pos + blockSize).arrayBuffer()));
    }
    return proof.finish();
  }

  // A newly created empty file is a reservation, not a receipt (including
  // for a zero-byte attachment). createWritable stages changes until close.
  async function target(dir, path, receipts, signal) {
    const name = path.split('/').pop();
    let handle = await lookup(dir, name);
    let record = await receipts.get(path);
    signal.throwIfAborted();
    if (!handle) {
      handle = await dir.getFileHandle(name, {create: true});
      const file = await handle.getFile();
      if (file.size) throw conflict(path);
      record = {handle, size: 0, modified: file.lastModified, complete: false};
      await receipts.put(path, record);
    } else if (!record || !await handle.isSameEntry(record.handle)) throw conflict(path);

    const file = await handle.getFile();
    const unchanged = file.size === record.size && file.lastModified === record.modified;
    if (record.prepared && file.size === record.prepared.size && (file.size || record.size) &&
        await fingerprint(file, signal) === record.prepared.hash) {
      // Nonempty committed bytes (or a committed truncation) distinguish the
      // published swap from the original reservation. Empty -> empty cannot.
      record = {handle, size: file.size, modified: file.lastModified, hash: record.prepared.hash, complete: true};
      await receipts.put(path, record);
    } else if (record.prepared?.size === 0 && !file.size && !record.size && !record.complete) {
      // The browser may update mtime even on an empty -> empty close. Without
      // its ACK this is still an owned reservation to retry, not a success.
      record = {handle, size: 0, modified: file.lastModified, complete: false};
      await receipts.put(path, record);
    } else if (!unchanged) throw conflict(path);

    async function confirmBase() {
      const current = await lookup(dir, name);
      if (!current || !await current.isSameEntry(handle)) throw conflict(path);
      const before = await current.getFile();
      if (before.size !== file.size || before.lastModified !== file.lastModified ||
          (record.complete && await fingerprint(before, signal) !== record.hash)) throw conflict(path);
    }
    return {file, handle, record, confirmBase, async commit(out, size, hash) {
      await confirmBase();
      await receipts.put(path, {...record, prepared: {size, hash}});
      signal.throwIfAborted();
      await out.close();
      const saved = await handle.getFile();
      if (saved.size !== size) throw new Error(`Size on disk does not match: ${path}`);
      // Once close succeeds, finish its receipt even if the user cancels.
      await receipts.put(path, {handle, size, modified: saved.lastModified, hash, complete: true});
    }};
  }

  function validate(page, after, snapshot, seen) {
    const invalid = () => { throw new Error('Invalid export manifest. No transcript was published.'); };
    if (!page || typeof page.archive_id !== 'string' || !/^[a-f0-9]{32}$/.test(page.archive_id) ||
        typeof page.revision !== 'string' || !/^[A-Za-z0-9_-]+$/.test(page.revision) ||
        !Array.isArray(page.items) || page.items.length > 25 || typeof page.has_more !== 'boolean') invalid();
    if (snapshot && (snapshot.archive_id !== page.archive_id || snapshot.revision !== page.revision)) {
      throw new Error('The archive changed during export. Retry to get the latest transcript.');
    }
    let sequence = after;
    for (const item of page.items) {
      if (!item || typeof item.id !== 'string' || !/^[a-f0-9]{32}$/.test(item.id) || seen.has(item.id) ||
          !Number.isSafeInteger(item.sequence) || item.sequence <= sequence || typeof item.entry !== 'string') invalid();
      seen.add(item.id);
      sequence = item.sequence;
      if (item.file == null) continue;
      const {name, path, size, download_url} = item.file;
      const prefix = `files/${item.id}-`;
      if (typeof name !== 'string' || !name || typeof path !== 'string' || !path.startsWith(prefix) ||
          !Number.isSafeInteger(size) || size < 0 || size > FerryFileLimit.maxBytes || download_url !== `/api/v1/files/${item.id}`) invalid();
      const base = path.slice(prefix.length);
      if (!/^[A-Za-z0-9._-]{1,120}$/.test(base) || base.endsWith('.')) invalid();
    }
    if (!Number.isSafeInteger(page.next_cursor) || page.next_cursor !== sequence ||
        (page.has_more && (!page.items.length || page.next_cursor <= after))) invalid();
    return page;
  }

  async function download(item, dir, receipts, get, signal, progress) {
    const {path, size} = item.file;
    const output = await target(dir, path, receipts, signal);
    if (output.record.complete) {
      if (output.file.size !== size) throw conflict(path);
      await output.confirmBase();
      return false;
    }
    signal.throwIfAborted();
    // Construct the endpoint from the validated ID; never follow a redirect
    // or give a manifest-supplied URL a bearer header.
    const response = await get(`/api/v1/files/${item.id}`, signal);
    if (!response.body) throw new Error('Missing download stream.');
    const reader = response.body.getReader();
    let out;
    try {
      out = await output.handle.createWritable({mode: 'exclusive'});
      const proof = new Fingerprint();
      let received = 0;
      for (;;) {
        signal.throwIfAborted();
        const {value, done} = await reader.read();
        if (done) break;
        received += value.byteLength;
        if (received > size) throw new Error('Download exceeds the expected size.');
        await out.write(value);
        await proof.add(value);
        progress(received);
      }
      if (received !== size) throw new Error(`Received ${received} bytes; expected ${size}.`);
      await output.commit(out, size, await proof.finish());
      return true;
    } catch (error) {
      await reader.cancel().catch(() => {});
      await out?.abort().catch(() => {});
      throw error;
    } finally { reader.releaseLock(); }
  }

  function manifest(get, signal) {
    let after = 0, snapshot;
    const seen = new Set();
    async function next(checkSignal = signal) {
      if (checkSignal.aborted) throw new DOMException('Export cancelled.', 'AbortError');
      const params = new URLSearchParams({after, limit: 25});
      if (snapshot) params.set('revision', snapshot.revision);
      const response = await get(`/api/v1/export?${params}`, checkSignal);
      const page = validate(await response.json(), after, snapshot, seen);
      if (checkSignal.aborted) throw new DOMException('Export cancelled.', 'AbortError');
      snapshot ??= {archive_id: page.archive_id, revision: page.revision};
      after = page.next_cursor;
      return page;
    }
    return {next, async verify(checkSignal) {
      const end = await next(checkSignal);
      if (end.items.length || end.has_more) throw new Error('Inconsistent final export page.');
    }};
  }

  async function run(parent, get, signal, report, showBatch) {
    let archive, files, transcript, receipts, writer;
    let offset = 0, saved = 0, skipped = 0;
    const pages = manifest(get, signal), proof = new Fingerprint();
    const totals = () => `${saved} saved · ${skipped} already saved`;
    const db = await openJournal();
    try {
      for (;;) {
        report(`Reading the timeline… ${totals()}`);
        const page = await pages.next();
        signal.throwIfAborted();
        if (!archive) {
          archive = page.archive_id;
          const dir = await archiveDirectory(parent, page.archive_id, signal);
          receipts = await receiptsFor(db, page.archive_id, dir);
          signal.throwIfAborted();
          files = await directory(dir, 'files');
          transcript = await target(dir, 'conversation.txt', receipts, signal);
        }
        signal.throwIfAborted();
        const attachments = page.items.filter(item => item.file);
        const update = showBatch(attachments);
        for (const item of attachments) {
          const {path, size} = item.file;
          report(`Processing ${path} · ${totals()}`);
          update(item, 'Checking');
          let last = -Infinity;
          const progress = bytes => {
            if (bytes !== size && performance.now() - last < 200) return;
            update(item, `Saving · ${bytes} / ${size} bytes`);
            last = performance.now();
          };
          try {
            const downloaded = await download(item, files, receipts, get, signal, progress);
            if (downloaded) saved++; else skipped++;
            update(item, downloaded ? 'Saved' : 'Already saved');
          } catch (error) {
            update(item, 'Stopped');
            throw new Error(`${path}: ${error.message} (${totals()})`);
          }
        }
        const bytes = encoder.encode(page.items.map(item => item.entry).join(''));
        // Don't even open a writable if the previous transcript is identical.
        // On the first difference, preserve its matching prefix in the swap.
        if (!writer && (!transcript.record.complete || transcript.file.size < offset + bytes.length ||
            !bytesEqual(bytes, new Uint8Array(await transcript.file.slice(offset, offset + bytes.length).arrayBuffer())))) {
          writer = await transcript.handle.createWritable({mode: 'exclusive', keepExistingData: offset > 0});
          if (offset) await writer.seek(offset);
        }
        signal.throwIfAborted();
        if (writer) await writer.write(bytes);
        await proof.add(bytes);
        offset += bytes.length;
        if (!page.has_more) break;
      }
      report(`Verifying the transcript… ${totals()}`);
      // A recall/edit may land during the final attachment, even on a
      // one-page archive. Never publish its now-stale snapshot as current.
      await pages.verify();
      signal.throwIfAborted();
      if (!writer && transcript.file.size !== offset) writer = await transcript.handle.createWritable({mode: 'exclusive', keepExistingData: true});
      if (writer) {
        await writer.truncate(offset);
        await transcript.commit(writer, offset, await proof.finish());
        writer = null;
      } else {
        await transcript.confirmBase();
      }
      signal.throwIfAborted();
      return `Export complete: ${totals()}. Transcript: Ferry-${archive}/${transcript.handle.name}`;
    } finally {
      if (writer) await writer.abort().catch(() => {});
      db.close();
    }
  }

  // Only the transcript is assembled locally. Never fetch attachment bytes or
  // mint a ticket while preparing the list, even for a zero-byte attachment.
  async function prepareDownloads(pages, signal) {
    const files = [], maxTranscriptBytes = 32 * 1024 * 1024;
    let parts = [], size = 0;
    for (;;) {
      const page = await bounded(signal, s => pages.next(s));
      if (parts) {
        const part = new Blob(page.items.map(item => item.entry)); // UTF-8, no newline conversion
        size += part.size;
        if (size <= maxTranscriptBytes) parts.push(part);
        else parts = null; // Keep attachments available without a partial transcript.
      }
      for (const {id, file} of page.items) {
        if (file) files.push({id, name: file.name, size: file.size, ...(file.media_type === undefined ? {} : {media_type:file.media_type}),
          ...(file.presentation === undefined ? {} : {presentation:file.presentation})});
      }
      if (!page.has_more) break;
    }
    await bounded(signal, s => pages.verify(s));
    return {files, transcript: parts && new Blob(parts, {type: 'text/plain;charset=utf-8'})};
  }

  async function ticketFor(file, request, signal) {
    const response = await request(`/api/v1/files/${file.id}/link`, signal, 'POST');
    const {url} = await response.json();
    if (typeof url !== 'string' || !/^\/api\/v1\/downloads\/[A-Za-z0-9_-]{43}$/.test(url)) throw new Error('Invalid download link.');
    return url;
  }

  async function zipTicket(request, signal) {
    const response = await request('/api/v1/export/zip-link', signal, 'POST');
    return zipURL(await response.json());
  }

  function zipURL({url, expires_at}) {
    if (typeof url !== 'string' || !/^\/api\/v1\/export\/downloads\/[A-Za-z0-9_-]{43}$/.test(url) ||
        typeof expires_at !== 'string' || !/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d)$/.test(expires_at) ||
        !Number.isFinite(Date.parse(expires_at))) throw new Error('Invalid ZIP ticket.');
    return new URL(url, location.origin).href;
  }

  function downloadLink(url, name) {
    const link = document.createElement('a');
    link.href = url;
    link.download = name;
    link.referrerPolicy = 'no-referrer';
    link.textContent = `Download ${name}`;
    return link;
  }

  // The ticket itself needs no Authorization. Prefer one browser-managed
  // download; offer another gesture only if the first navigation was denied.
  function handOffZIP(url, status, current) {
    const link = downloadLink(url, '');
    link.textContent = 'Download this ZIP';
    document.body.append(link);
    let handedOff;
    try { handedOff = link.dispatchEvent(new MouseEvent('click', {bubbles: true, cancelable: true, view: window})); }
    catch { handedOff = false; }
    finally { link.remove(); }
    if (!current()) return;
    const requested = 'ZIP requested. Check your browser’s downloads.';
    if (handedOff) status.textContent = requested;
    else {
      status.replaceChildren('Download blocked. ', link);
      link.addEventListener('click', e => {
        if (!status.contains(link) || !current()) {
          e.preventDefault();
          if (status.contains(link)) status.textContent = 'ZIP no longer available. Request it again.';
        } else status.textContent = requested;
      });
    }
  }

  function handOff(link) {
    document.body.append(link);
    try { link.click(); } finally { link.remove(); }
  }

  // Cover the response body as well as the initial request.
  async function bounded(signal, operation) {
    const controller = new AbortController(), abort = () => controller.abort();
    if (signal.aborted) abort(); else signal.addEventListener('abort', abort, {once: true});
    const timer = setTimeout(abort, 15000);
    try { return await operation(controller.signal); }
    catch (error) { if (controller.signal.aborted && !signal.aborted) throw new Error('Request timed out.'); throw error; }
    finally { clearTimeout(timer); signal.removeEventListener('abort', abort); }
  }

  // MIME metadata identifies renamed images; names still select other glyphs.
  // Preview bytes and decoded pixels follow the shared image policy.
  const audioIconPath = 'M9 17V5l10-2v12 M9 8l10-2 M9 17a3 2 0 1 1-6 0 3 2 0 1 1 6 0 M19 15a3 2 0 1 1-6 0 3 2 0 1 1 6 0';
  const videoIconPath = 'M3 5h18v14H3z M10 9l5 3-5 3z';
  const fileKinds = [
    [/\.(png|jpe?g|gif|webp|avif|bmp|hei[cf]|tiff?|svg)$/i, 'Image', 'M3 4h18v16H3z M3 16l5-5 5 5 3-3 5 5 M15 8h.01'],
    [/\.(txt|md|log|csv|json|xml|ya?ml)$/i, 'Text', 'M5 3h14v18H5z M8 8h8 M8 12h8 M8 16h5'],
    [/\.(pdf|docx?|xlsx?|pptx?|od[tps]|rtf)$/i, 'Document', 'M5 3h9l5 5v13H5z M14 3v6h5 M8 14h8 M8 17h5'],
    [/\.(zip|7z|rar|tar|gz|bz2|xz)$/i, 'Archive', 'M3 4h18v4H3z M5 8v12h14V8 M10 12h4'],
    [/\.(mp3|m4a|wav|ogg|oga|opus|flac|aac|weba)$/i, 'Audio', audioIconPath],
    [/\.(mp4|m4v|mov|qt|webm|mkv|ogv|avi)$/i, 'Video', videoIconPath],
  ];
  const otherFile = [null, 'File', 'M5 3h9l5 5v13H5z M14 3v6h5'];

  const rasterTypes = new Set(['image/png', 'image/jpeg', 'image/gif', 'image/webp', 'image/avif', 'image/bmp', 'image/x-ms-bmp', 'image/heic', 'image/heif']);
  function previewType(file) {
    // The stored MIME type wins over a renamed/missing extension. Older
    // manifests have no MIME type, so keep a conservative name fallback.
    if (file.media_type !== undefined) {
      const type = typeof file.media_type === 'string' ? file.media_type.split(';')[0].trim().toLowerCase() : '';
      return rasterTypes.has(type) ? type : '';
    }
    const extension = /\.([^.]+)$/.exec(file.name)?.[1].toLowerCase();
    return ({png:'image/png', jpg:'image/jpeg', jpeg:'image/jpeg', gif:'image/gif',
      webp:'image/webp', avif:'image/avif', bmp:'image/bmp', heic:'image/heic', heif:'image/heif'})[extension] || '';
  }

  async function readExportPreview(file, type, request, previewThumbnail, signal) {
    const path = `/api/v1/files/${file.id}`;
    // A capable client can share its persistent thumbnail store. A failure
    // there is final for this attempt: it must not trigger an original read.
    const cached = await previewThumbnail?.({id:file.id, file:{name:file.name, media_type:type,
      size:file.size, presentation:file.presentation, download_url:path}}, signal);
    signal.throwIfAborted();
    if (cached != null) {
      if (!(cached instanceof Blob) || !cached.size || cached.size > 384 * 1024 ||
          cached.type !== 'image/jpeg') throw new Error('Invalid thumbnail.');
      const header = rasterHeader(new Uint8Array(await cached.slice(0, 65536).arrayBuffer()));
      signal.throwIfAborted();
      if (header?.type !== 'image/jpeg' || !(header.width > 0 && header.height > 0) ||
          Math.max(header.width, header.height) > 512) throw new Error('Invalid thumbnail dimensions.');
      return cached;
    }
    const rendering = type === 'image/heic' || type === 'image/heif';
    const response = await request(path + (rendering ? '/preview' : ''), signal);
    const responseType = response.headers.get('Content-Type')?.split(';')[0].trim().toLowerCase();
    if (!response.ok || !rasterTypes.has(responseType) || rendering && responseType !== 'image/jpeg') {
      await response.body?.cancel(); throw new Error('Not an image preview.');
    }
    const blob = await boundedPreviewBlob(response, rendering ? FerryImageLimit.previewBytes(file.presentation) : file.size);
    signal.throwIfAborted();
    if (!rendering && blob.size !== file.size) throw new Error('Incomplete image file.');
    return blob.slice(0, blob.size, responseType);
  }

  function downloadButtons(job, request, currentButton, downloadOne, previewThumbnail) {
    let preview;
    const controls = new WeakMap(), schedule = createImagePreviewQueue();
    function release() {
      if (!preview) return;
      const {button, controller, image, url} = preview;
      preview = null;
      controller.abort();
      button.removeAttribute('aria-busy');
      controls.get(button)?.setAttribute('aria-pressed', 'false');
      if (image) { image.removeAttribute('src'); image.remove(); }
      if (url) URL.revokeObjectURL(url);
    }
    job.signal.addEventListener('abort', release, {once: true});
    function makeButton(file) {
      const {id, name, size} = file, type = previewType(file);
      const [, kind, path] = type ? fileKinds[0] : fileKinds.find(([pattern]) => pattern.test(name)) || otherFile;
      const button = document.createElement('button'), copy = document.createElement('span');
      const label = document.createElement('span'), details = document.createElement('small');
      button.type = 'button'; button.className = 'secondary export-item';
      label.id = `export-name-${id || 'transcript'}`; label.textContent = `Download ${name}`;
      details.id = `export-info-${id || 'transcript'}`;
      const description = `${kind} · ${formatSize(size)}`;
      details.textContent = description;
      button.setAttribute('aria-labelledby', label.id);
      button.setAttribute('aria-describedby', details.id);
      copy.className = 'export-item-copy'; copy.append(label, details);
      button.append(createIcon([path], 'action-icon'), copy);
      const thumbnail = id && type && canPreviewImage(type, size, file.presentation);
      button.classList.toggle('has-thumbnail', !!thumbnail);
      async function show(pinned = false) {
        if (!thumbnail || !currentButton(button) || preview?.button === button) return;
        release();
        const visit = preview = {id, button, pinned, controller: new AbortController()};
        button.setAttribute('aria-busy', 'true');
        details.textContent = description;
        try {
          await schedule(visit.controller.signal, async () => {
            const blob = await bounded(visit.controller.signal,
              s => readExportPreview(file, type, request, previewThumbnail, s));
            visit.controller.signal.throwIfAborted();
            const header = rasterHeader(new Uint8Array(await blob.slice(0, 65536).arrayBuffer()));
            visit.controller.signal.throwIfAborted();
            if (header) imagePreviewPixels(header);
            if (preview !== visit || !currentButton(button)) return;
            const image = visit.image = document.createElement('img');
            image.alt = ''; // The named download remains its own control.
            image.src = visit.url = URL.createObjectURL(blob);
            await decodeImagePreview(image, visit.controller.signal);
            visit.controller.signal.throwIfAborted();
            imagePreviewPixels(image);
            if (preview === visit && currentButton(button)) {
              button.append(image);
              controls.get(button)?.setAttribute('aria-pressed', 'true');
            }
          });
        } catch {
          if (preview === visit) {
            if (!visit.controller.signal.aborted && currentButton(button)) details.textContent = description + ' · Preview unavailable';
            if (visit.image) { visit.image.removeAttribute('src'); visit.image.remove(); }
            if (visit.url) { URL.revokeObjectURL(visit.url); visit.url = null; }
          }
        } finally {
          if (preview === visit) button.removeAttribute('aria-busy');
        }
      }
      function leave() { if (preview?.button === button && !preview.pinned) release(); }
      function close() { if (preview?.button === button) release(); }
      // Layout and passive focus still fetch no bytes. A separate explicit
      // Preview action makes the same preview available to touch and keyboard.
      button.onpointermove = e => { if (e.pointerType !== 'touch' && !e.buttons && (e.movementX || e.movementY)) void show(); };
      button.onpointerleave = button.onpointercancel = leave;
      button.onkeydown = e => {
        if (e.key === 'Escape') close();
        if (e.repeat && e.key === 'Enter') e.preventDefault();
      };
      button.onclick = e => { if (e.detail <= 1) downloadOne(button, id ? file : null); };
      if (thumbnail) {
        const control = document.createElement('button');
        control.type = 'button'; control.className = 'secondary export-preview';
        control.textContent = 'Preview'; control.setAttribute('aria-label', 'Preview ' + name);
        control.setAttribute('aria-pressed', 'false');
        control.setAttribute('aria-describedby', details.id);
        control.onclick = e => {
          if (e.detail > 1 || !currentButton(button)) return;
          const visible = preview?.button === button && preview.image?.isConnected;
          if (preview?.button === button) release();
          if (!visible) void show(true);
        };
        control.onkeydown = e => {
          if (e.key === 'Escape') close();
          if (e.repeat && ['Enter', ' '].includes(e.key)) e.preventDefault();
        };
        controls.set(button, control);
      }
      return button;
    }
    return {makeButton, previewControl: button => controls.get(button), releasePreview: release,
      invalidatePreview(id) { if (preview?.id === id) release(); },
      get activePreviewID() { return preview && (preview.button.hasAttribute('aria-busy') || preview.image?.isConnected) ? preview.id : null; }};
  }

  function manager({session, request, previewThumbnail}) {
    const start = document.querySelector('#export-start'), cancel = document.querySelector('#export-cancel');
    const status = document.querySelector('#export-status');
    const zip = document.querySelector('#export-zip'), zipStatus = document.querySelector('#export-zip-status');
    const batch = document.querySelector('#export-batch'), queue = document.querySelector('#export-queue');
    const prepare = document.querySelector('#export-prepare'), downloads = document.querySelector('#export-downloads');
    const transcriptRow = document.querySelector('#export-transcript-row'), files = document.querySelector('#export-files');
    const pager = document.querySelector('#export-pager'), pageNumber = document.querySelector('#export-page-number');
    const previous = document.querySelector('#export-prev'), next = document.querySelector('#export-next');
    const individual = document.querySelector('#export-individual');
    const footer = document.querySelector('#export-footer'), folderActions = document.querySelector('#export-folder-actions');
    function showBatch(items) {
      const rows = new Map();
      queue.replaceChildren();
      batch.hidden = !items.length;
      for (const item of items) {
        const li = document.createElement('li'), state = document.createElement('small');
        state.textContent = 'Queued';
        li.append(`${item.file.name} — `, state);
        queue.append(li);
        rows.set(item, state);
      }
      return (item, text) => { rows.get(item).textContent = text; };
    }
    let active = null;
    const supported = window.isSecureContext && typeof window.showDirectoryPicker === 'function' &&
      typeof navigator.locks?.request === 'function' && typeof AbortSignal.prototype.throwIfAborted === 'function' &&
      'indexedDB' in window && !!crypto.subtle;
    document.querySelector('#export-folder').hidden = start.hidden = start.disabled = !supported;

    function begin(method) {
      const identity = session();
      if (!identity || identity.aborted || document.hidden) return null;
      // A prepared list is idle unless a file is being requested. Switching
      // methods is deliberate: discard its previews, transcript and manual link.
      if (method === 'zip' && active?.method === 'separate' && active.identity === identity &&
          !downloads.hidden && !individual.hasAttribute('aria-disabled')) stop();
      if (active) return null;
      const controller = new AbortController();
      active = {controller, signal: controller.signal, identity, method};
      identity.addEventListener('abort', stop, {once: true});
      zipStatus.replaceChildren(); // Discard any unused manual link.
      // Read focus before disabling: a disabled focused button drops focus to the body.
      const transferFocus = document.activeElement === (method === 'separate' ? prepare : start);
      start.disabled = prepare.disabled = true;
      if (method === 'zip') {
        zip.setAttribute('aria-disabled', 'true'); // Keep keyboard focus; active guards repeated clicks.
        return active;
      }
      zip.disabled = true;
      const browser = method === 'separate';
      // Only one job can run. Keep its live feedback and cancel control in the
      // method that owns it, including while the picker/manifest is pending.
      (browser ? footer : folderActions).append(cancel);
      (browser ? prepare : folderActions).after(status);
      footer.hidden = !browser;
      cancel.textContent = browser ? 'Cancel preparation' : 'Cancel export';
      prepare.hidden = browser;
      cancel.hidden = false;
      if (transferFocus) cancel.focus({preventScroll: true});
      showBatch([]);
      return active;
    }
    function finish(job) {
      if (active !== job) return;
      job.controller.abort();
      job.identity.removeEventListener('abort', stop);
      active = null;
      start.disabled = !supported;
      prepare.disabled = zip.disabled = false;
      zip.removeAttribute('aria-disabled');
      if (job.method === 'zip') return;
      if (job.url) URL.revokeObjectURL(job.url);
      const transferFocus = document.activeElement === cancel || downloads.contains(document.activeElement);
      const browser = job.method === 'separate';
      if (browser) prepare.after(status);
      downloads.hidden = true;
      files.replaceChildren();
      transcriptRow.replaceChildren();
      individual.removeAttribute('aria-disabled');
      previous.onclick = next.onclick = null;
      pager.hidden = true;
      pageNumber.textContent = '';
      prepare.hidden = false;
      footer.hidden = cancel.hidden = true;
      if (transferFocus && !document.hidden) (browser ? prepare : start).focus();
    }
    function stop() {
      zipStatus.replaceChildren();
      if (!active) return;
      if (active.method === 'zip') return finish(active);
      if (active.method === 'folder') return active.controller.abort(); // Let the writer unwind before releasing the lock.
      finish(active);
      status.textContent = 'Download list closed.';
    }
    function reset() { stop(); showBatch([]); status.textContent = ''; start.textContent = 'Choose folder and export'; }
    cancel.addEventListener('click', stop);
    document.addEventListener('visibilitychange', () => { if (document.hidden) stop(); });
    window.addEventListener('pagehide', stop);
    zip.addEventListener('keydown', event => {
      if (event.repeat && event.key === 'Enter') event.preventDefault();
    });
    zip.addEventListener('click', async event => {
      if (event.detail > 1) return;
      const job = begin('zip');
      if (!job) return;
      const current = () => !job.signal.aborted && !document.hidden && session() === job.identity;
      zipStatus.textContent = 'Requesting ZIP…';
      try {
        const url = await bounded(job.signal, signal => zipTicket(request, signal));
        if (!current()) return;
        handOffZIP(url, zipStatus, () => session() === job.identity && !job.identity.aborted && !document.hidden);
      } catch {
        if (current()) zipStatus.textContent = 'ZIP unavailable. Try Separate files below, or check for a server update.';
      } finally { finish(job); }
    });
    start.addEventListener('click', async () => {
      const job = supported && begin('folder');
      if (!job) return;
      const {identity, signal} = job;
      status.textContent = 'Choose the parent folder.';
      const report = text => { if (!signal.aborted) status.textContent = text; };
      try {
        // Invoke the picker directly in the click (transient user activation).
        const parent = await window.showDirectoryPicker({id: 'ferry-export', mode: 'readwrite'});
        signal.throwIfAborted();
        const result = await navigator.locks.request('ferry-web-export', {ifAvailable: true}, lock => {
          if (!lock) throw new Error('Another Ferry tab is exporting. Wait for it to finish.');
          return run(parent, request, signal, report, showBatch);
        });
        signal.throwIfAborted();
        report(result);
        start.textContent = 'Update export';
      } catch (error) {
        if (!identity.aborted) {
          status.textContent = signal.aborted || error.name === 'AbortError' ? 'Export cancelled. Retry in the same parent folder to continue.' : `Export stopped: ${error.message}`;
          start.textContent = 'Retry export';
        }
      } finally { finish(job); }
    });
    prepare.addEventListener('click', async () => {
      const job = begin('separate');
      if (!job) return;
      const {signal} = job, pages = manifest(request, signal);
      const current = () => !signal.aborted && !document.hidden && session() === job.identity;
      const currentButton = button => current() && individual.contains(button);
      function discard(error) {
        if (!current()) return;
        finish(job);
        status.textContent = `Downloads unavailable: ${error.message} Prepare the list again.`;
      }
      async function downloadOne(button, file) {
        if (!currentButton(button) || individual.hasAttribute('aria-disabled')) return;
        // Keep keyboard focus on the chosen download while its handoff is pending.
        individual.setAttribute('aria-disabled', 'true');
        zip.disabled = true;
        button.after(status); // Any manual handoff link follows the file the user chose.
        const name = file?.name ?? 'conversation.txt';
        status.textContent = `Requesting ${name}…`;
        // A prepared list can sit open across edits, recalls or revocation.
        try { await bounded(signal, s => pages.verify(s)); } catch (error) { discard(error); return; }
        try {
          if (!current()) return;
          const url = file ? await bounded(signal, s => ticketFor(file, request, s)) : job.url;
          if (!current()) return;
          const link = downloadLink(url, name);
          if (navigator.userActivation?.isActive) {
            handOff(link);
            status.textContent = `Download requested: ${name}. Check your browser’s downloads.`;
          } else {
            // A slow revision check/ticket can outlive the click. Don't ask
            // the browser to allow automatic downloads; offer a real link.
            link.addEventListener('click', e => {
              if (!currentButton(button) || !status.contains(link)) e.preventDefault();
            });
            status.replaceChildren('Ready: ', link, '. If the link expires, choose the file again.');
          }
        } catch (error) {
          if (current()) status.textContent = `Could not request ${name}: ${error.message} Try again.`;
        } finally {
          if (current()) {
            individual.removeAttribute('aria-disabled');
            zip.disabled = false;
          }
        }
      }
      status.textContent = 'Reading the timeline for browser downloads…';
      try {
        const list = await prepareDownloads(pages, signal);
        if (!current()) return;
        if (list.transcript) job.url = URL.createObjectURL(list.transcript);
        const previewState = job.previews = downloadButtons(job, request, currentButton, downloadOne, previewThumbnail);
        const {makeButton, previewControl, releasePreview} = previewState;
        const transcript = job.url ? makeButton({name: 'conversation.txt', size: list.transcript.size}) : document.createElement('button');
        transcript.id = 'export-transcript';
        if (!job.url) {
          transcript.className = 'secondary'; transcript.disabled = true;
          transcript.textContent = 'Transcript exceeds 32 MiB. Use the full ZIP for the transcript.';
        }
        transcriptRow.append(transcript);
        const pageSize = 25, pageCount = Math.max(1, Math.ceil(list.files.length / pageSize));
        const summary = `${list.files.length} attachment${list.files.length === 1 ? '' : 's'}. ${job.url ? 'Transcript ready.' : 'Only attachments are available here; the transcript exceeds 32 MiB.'}`;
        let page = 1;
        function showPage(number, control) {
          if (!current() || individual.hasAttribute('aria-disabled') || number < 1 || number > pageCount) return;
          releasePreview(); // A removed row needn't receive pointerleave.
          if (individual.contains(status)) {
            status.textContent = summary; // Discard the previous choice's manual link.
            prepare.after(status);
          }
          page = number;
          const offset = (page - 1) * pageSize;
          files.start = offset + 1;
          files.replaceChildren(...list.files.slice(offset, offset + pageSize).map(file => {
            const li = document.createElement('li');
            const button = makeButton(file), control = previewControl(button);
            li.append(button);
            if (control) { li.className = 'has-preview-control'; li.append(control); }
            return li;
          }));
          previous.disabled = page === 1;
          next.disabled = page === pageCount;
          pageNumber.textContent = `Page ${page} of ${pageCount}`;
          // At a boundary keep focus in the pager, never on a download button.
          if (control) (control.disabled ? pageNumber : control).focus();
        }
        pager.hidden = pageCount === 1;
        previous.onclick = () => showPage(page - 1, previous);
        next.onclick = () => showPage(page + 1, next);
        showPage(1);
        downloads.hidden = zip.disabled = false;
        cancel.textContent = 'Close download list';
        if (document.activeElement === cancel) document.querySelector('#export-list-title').focus();
        status.textContent = summary;
      } catch (error) { discard(error); }
    });
    return {stop, reset, invalidatePreview: id => active?.previews?.invalidatePreview(id),
      get activePreviewID() { return active?.previews?.activePreviewID ?? null; }, get busy() {
      return !!active && (active.method !== 'separate' || downloads.hidden || individual.hasAttribute('aria-disabled'));
    }};
  }
  return {manager, zipURL, handOffZIP, ticketFor, bounded, audioIconPath, videoIconPath};
})();
