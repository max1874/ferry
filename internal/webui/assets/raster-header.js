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
