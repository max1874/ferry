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
          !Number.isSafeInteger(size) || size < 0 || size > 512 * 1024 * 1024 || download_url !== `/api/v1/files/${item.id}`) invalid();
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
    async function next() {
      if (signal.aborted) throw new DOMException('Export cancelled.', 'AbortError');
      const params = new URLSearchParams({after, limit: 25});
      if (snapshot) params.set('revision', snapshot.revision);
      const response = await get(`/api/v1/export?${params}`, signal);
      const page = validate(await response.json(), after, snapshot, seen);
      if (signal.aborted) throw new DOMException('Export cancelled.', 'AbortError');
      snapshot ??= {archive_id: page.archive_id, revision: page.revision};
      after = page.next_cursor;
      return page;
    }
    return {next, async verify() {
      const end = await next();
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
  async function prepareDownloads(pages) {
    const files = [], maxTranscriptBytes = 32 * 1024 * 1024;
    let parts = [], size = 0;
    for (;;) {
      const page = await pages.next();
      if (parts) {
        const part = new Blob(page.items.map(item => item.entry)); // UTF-8, no newline conversion
        size += part.size;
        if (size <= maxTranscriptBytes) parts.push(part);
        else parts = null; // Keep attachments available without a partial transcript.
      }
      for (const {id, file} of page.items) {
        if (file) files.push({id, name: file.name});
      }
      if (!page.has_more) break;
    }
    await pages.verify();
    return {files, transcript: parts && new Blob(parts, {type: 'text/plain;charset=utf-8'})};
  }

  function manager({session, request}) {
    const start = document.querySelector('#export-start'), cancel = document.querySelector('#export-cancel');
    const status = document.querySelector('#export-status'), help = document.querySelector('#export-help');
    const batch = document.querySelector('#export-batch'), queue = document.querySelector('#export-queue');
    const prepare = document.querySelector('#export-prepare'), downloads = document.querySelector('#export-downloads');
    const transcript = document.querySelector('#export-transcript'), files = document.querySelector('#export-files');
    const more = document.querySelector('#export-more');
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
    function offerDownloads(offer) { help.hidden = prepare.hidden = !offer; }
    offerDownloads(!supported);

    function begin(browser) {
      const identity = session();
      if (!identity || identity.aborted || active || document.hidden) return null;
      const controller = new AbortController();
      active = {controller, signal: controller.signal, identity, browser};
      identity.addEventListener('abort', stop, {once: true});
      start.disabled = prepare.disabled = true;
      cancel.hidden = false;
      showBatch([]);
      return active;
    }
    function finish(job) {
      if (active !== job) return;
      job.controller.abort();
      job.identity.removeEventListener('abort', stop);
      if (job.url) URL.revokeObjectURL(job.url);
      downloads.hidden = true;
      files.replaceChildren();
      transcript.onclick = more.onclick = null;
      active = null;
      start.disabled = !supported;
      prepare.disabled = false;
      cancel.hidden = true;
      cancel.textContent = 'Cancel export';
    }
    function stop() {
      if (!active) return;
      if (!active.browser) return active.controller.abort(); // Let the writer unwind before releasing the lock.
      finish(active);
      status.textContent = 'Download list closed.';
    }
    function reset() { stop(); offerDownloads(!supported); showBatch([]); status.textContent = ''; start.textContent = 'Choose folder and export'; }
    cancel.addEventListener('click', stop);
    document.addEventListener('visibilitychange', () => { if (document.hidden) stop(); });
    window.addEventListener('pagehide', stop);
    start.addEventListener('click', async () => {
      const job = supported && begin(false);
      if (!job) return;
      const {identity, signal} = job;
      offerDownloads(false);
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
          offerDownloads(true);
          status.textContent = signal.aborted || error.name === 'AbortError' ? 'Export cancelled. Retry in the same parent folder to continue.' : `Export stopped: ${error.message}`;
          start.textContent = 'Retry export';
        }
      } finally { finish(job); }
    });
    prepare.addEventListener('click', async () => {
      const job = begin(true);
      if (!job) return;
      const {signal} = job, pages = manifest(request, signal);
      const current = () => !signal.aborted && !document.hidden && session() === job.identity;
      function discard(error) {
        if (!current()) return;
        finish(job);
        status.textContent = `Downloads unavailable: ${error.message} Prepare the list again.`;
      }
      async function downloadOne(file) {
        if (!current() || downloads.disabled) return;
        downloads.disabled = true;
        const name = file?.name ?? 'conversation.txt';
        status.textContent = `Requesting ${name}…`;
        // A prepared list can sit open across edits, recalls or revocation.
        try { await pages.verify(); } catch (error) { discard(error); return; }
        try {
          if (!current()) return;
          let url = job.url;
          if (file) {
            const response = await request(`/api/v1/files/${file.id}/link`, signal, 'POST');
            ({url} = await response.json());
            if (typeof url !== 'string' || !/^\/api\/v1\/downloads\/[A-Za-z0-9_-]{43}$/.test(url)) throw new Error('Invalid download link.');
          }
          if (!current()) return;
          const link = document.createElement('a');
          link.href = url;
          link.download = name;
          if (navigator.userActivation?.isActive) {
            document.body.append(link);
            link.click();
            link.remove();
            status.textContent = `Download requested: ${name}. Check your browser’s downloads.`;
          } else {
            // A slow revision check/ticket can outlive the click. Don't ask
            // the browser to allow automatic downloads; offer a real link.
            link.textContent = `Download ${name}`;
            status.replaceChildren('Ready: ', link, '. If the link expires, choose the file again.');
          }
        } catch (error) {
          if (current()) status.textContent = `Could not request ${name}: ${error.message} Try again.`;
        } finally { if (current()) downloads.disabled = false; }
      }
      status.textContent = 'Reading the timeline for browser downloads…';
      try {
        const list = await prepareDownloads(pages);
        if (!current()) return;
        if (list.transcript) job.url = URL.createObjectURL(list.transcript);
        transcript.disabled = !job.url;
        transcript.textContent = job.url ? 'Download conversation.txt' : 'Transcript exceeds 32 MiB. Use ferry-export for the transcript.';
        transcript.onclick = () => downloadOne();
        function showMore() {
          const offset = files.childElementCount;
          for (const file of list.files.slice(offset, offset + 50)) {
            const li = document.createElement('li'), button = document.createElement('button');
            button.type = 'button';
            button.className = 'secondary';
            button.textContent = `Download ${file.name}`;
            button.onclick = () => downloadOne(file);
            li.append(button);
            files.append(li);
          }
          more.hidden = files.childElementCount >= list.files.length;
        }
        more.onclick = showMore;
        showMore();
        downloads.disabled = downloads.hidden = false;
        cancel.textContent = 'Close download list';
        status.textContent = `${list.files.length} attachment${list.files.length === 1 ? '' : 's'}. Choose what to download.`;
      } catch (error) { discard(error); }
    });
    return {stop, reset};
  }
  return {manager};
})();
