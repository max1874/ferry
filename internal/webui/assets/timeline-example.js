// A settings illustration, not message data. Nothing resolves a URL or handles a click.
function renderTimelineExample({images, links, imageLimit = FerryImageLimit.legacyPreviewBytes, 'group-files': grouped, 'auto-youtube-thumbnails': automatic}) {
  const element = (tag, cls, text) => {
    const el = document.createElement(tag);
    if (cls) el.className = cls;
    if (text) el.textContent = text;
    return el;
  };
  const tile = (sky, sunX, silhouette, label) => {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 64 36');
    svg.setAttribute('role', 'img');
    svg.setAttribute('aria-label', label);
    // The palette and paths below are fixed local artwork, never preference or user strings.
    svg.innerHTML = `<rect width="64" height="36" fill="${sky}"/><circle cx="${sunX}" cy="11" r="5" fill="#ffe9b6"/>
      <path d="M0 23h64v13H0z" fill="#76b4b4"/><path d="${silhouette}" fill="#305663"/>`;
    return svg;
  };
  const bubble = (...children) => {
    const box = element('div', 'example-bubble');
    box.append(...children);
    return box;
  };
  const photos = [
    {name:'Pier.jpg', size:2, sky:'#f4bd9c', sun:49, shape:'M0 22h36v3H0z M8 25h3v9H8z M29 25h3v6h-3z', scene:'a pier at sunrise'},
    {name:'Cove.jpg', size:24, sky:'#b6ddcc', sun:16, shape:'M0 24Q12 13 23 20T43 23Q25 29 0 28Z', scene:'a sheltered cove'},
  ].map(photo => {
    const name = `${photo.name} · ${photo.size} MiB`;
    if (photo.size * FerryImageLimit.MiB > imageLimit) return element('span', 'example-file', name + ' · File');
    if (images !== 'auto') return element('span', '', name + ' · Preview on tap');
    const figure = element('figure', 'example-photo');
    figure.append(tile(photo.sky, photo.sun, photo.shape, photo.name + ': ' + photo.scene), element('figcaption', '', name));
    return figure;
  });

  const send = grouped ? [bubble(...photos)] : photos.map(photo => bubble(photo));
  if (grouped) {
    send[0].setAttribute('role', 'group');
    send[0].setAttribute('aria-label', 'Grouped photos');
  }
  const link = bubble();
  link.classList.add('example-link');
  link.append(element('span', '', 'YouTube video link'));
  if (links === 'card' && automatic) {
    link.append(tile('#bbd9ed', 49, 'M34 7v16H22z M36 11l8 12h-8z M20 25h26l-4 4H25z', 'Sample video thumbnail: a sailboat'),
      element('strong', '', 'Harbor tour'));
  }
  document.getElementById('timeline-example').replaceChildren(...send, link);
}
