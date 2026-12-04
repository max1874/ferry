const FerryTransfer = (() => {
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

  return {bounded, zipURL, handOffZIP, ticketFor};
})();
