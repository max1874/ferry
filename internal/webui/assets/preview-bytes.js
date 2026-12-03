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
