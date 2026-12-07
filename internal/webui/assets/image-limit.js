// A stored image's presentation is fixed when it is sent. Changing Settings
// never reclassifies old messages, and legacy messages keep their 8 MiB bound.
(() => {
  const MiB = 1024 ** 2, minBytes = MiB, maxBytes = 64 * MiB;
  globalThis.FerryImageLimit = Object.freeze({
    MiB, minBytes, maxBytes, defaultBytes: 16 * MiB, legacyPreviewBytes: 8 * MiB,
    previewPixels: 64_000_000, previewObjects: 12,
    valid: bytes => Number.isSafeInteger(bytes) && bytes >= minBytes && bytes <= maxBytes,
    format: bytes => `${Number((bytes / MiB).toFixed(2))} MiB`,
    previewBytes: presentation => presentation === undefined ? 8 * MiB : presentation === 'image' ? maxBytes : 0,
    sentAsFile: (file, message) => message?.kind === 'file' && /^[a-f0-9]{32}$/.test(message.id) &&
      message.file?.presentation === 'file' && message.file.size === file.size && message.file.name === file.name &&
      message.file.download_url === `/api/v1/files/${message.id}` &&
      typeof message.file.media_type === 'string' && message.file.media_type.toLowerCase().startsWith('image/'),
    notice: count => count ? `${count} ${count === 1 ? 'photo sent as a file' : 'photos sent as files'}. To send larger photos as images, increase Maximum image size in Settings → Timeline & sending.` : '',
  });
})();

// Timeline and gallery share one foreground read/decode slot. A cancelled
// waiter never starts a fetch; one failed task cannot stall later previews.
function createImagePreviewQueue() {
  let tail = Promise.resolve();
  return (signal, work) => {
    const previous = tail;
    let release;
    tail = new Promise(resolve => { release = resolve; });
    return (async () => {
      await previous;
      try { signal.throwIfAborted(); return await work(); }
      finally { release(); }
    })();
  };
}
function imagePreviewPixels(image) {
  const width = image.naturalWidth ?? image.width, height = image.naturalHeight ?? image.height;
  const pixels = width * height;
  if (!(width > 0 && height > 0 && Number.isSafeInteger(pixels) && pixels <= FerryImageLimit.previewPixels)) {
    throw new Error('Image dimensions exceed the preview limit. Download the original instead.');
  }
  return pixels;
}
