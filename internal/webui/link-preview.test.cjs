// Real embedded UI with controlled same-origin metadata and anonymous CDN responses.
const {test} = require('node:test');
const {decideConfirmation} = require('./confirmation-test.cjs');
const {clickMessageAction} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const id = 'fixtureABCD', video = `https://youtu.be/${id}?t=23#tour`, watch = `https://www.youtube.com/watch?v=${id}`;
const thumbnail = `https://i.ytimg.com/vi/${id}/hqdefault.jpg`;
const repo = 'https://github.com/Some-Owner/.github/?tab=readme#section';
const site = 'HTTPS://Example.ORG:443/%70ier?x=%26#map', home = 'https://www.youtube.com/';
const lan = 'http://[::1]:8080/status?view=queue#top', extra = 'https://example.test/extra';
const jpeg = Buffer.from('/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAACAAIDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAb/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFQEBAQAAAAAAAAAAAAAAAAAABQf/xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oADAMBAAIRAxEAPwCfAGqc/9k=', 'base64');
const jpgResponse = {status:200, headers:{'content-type':'image/jpeg','access-control-allow-origin':'*'}, body:jpeg};
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a1owAAAAASUVORK5CYII=', 'base64');
const {messageLinks, thumbnailJPEG, sitePreviewImage, previewDetails} = vm.runInNewContext(
  ['link-preview.js', 'site-preview.js'].map(file => readFileSync(path.join(__dirname, 'assets', file), 'utf8')).join('\n') +
  '\n;({messageLinks, thumbnailJPEG, sitePreviewImage, previewDetails})', {HTMLElement:class {}, customElements:{define() {}}, URL, Blob, Uint8Array, atob, btoa});

test('only literal validated providers get special handling; navigation and authorization use the exact token', () => {
  for (const url of [watch, `HTTPS://YouTube.COM:443/watch?t=1&v=${id}#x`, `https://m.youtube.com/shorts/${id}`, video]) {
    const [v,g] = messageLinks(`${url}\t${repo}`);
    assert.equal(v.href,url); assert.equal(v.id,id); assert.equal(g.href,repo); assert.equal(g.provider,'github');
  }
  for (const url of [home, `http://youtu.be/${id}`, `https://youtube.com.evil.test/watch?v=${id}`, `https://youtu.be:8443/${id}`,
    `https://youtube.com/watch?%76=other&v=${id}`, `https://youtube.com/watch?v&v=${id}`, `https://youtube.com/watch?v=${id}%2f`, `https://youtube.com/watch?v=${id}&v=${id}`, `https://youtu.be/${id}/extra`,
    `https://youtube.com/embed/${id}`, 'https://youtube.com/shorts/has.a.dot!!',
    'https://github.com/org', 'https://github.com/org/repo/issues', 'https://github.com/org/%2Fbad',
    'https://github.com/-org/name', 'https://github.com/org/..', 'https://github.com/skipped/../org/repo',
    'https://github.com/org/repo/..', 'https://github.com/org//repo']) assert.equal(messageLinks(url)[0].provider,undefined,url);
  const raw = `  Sites:\t(${site}), "${home}"\n${site}  ${lan}  ${extra} <img src=x>`;
  const expected = [site,home,site,lan,extra];
  assert.deepEqual(Array.from(messageLinks(raw), l => l.href),expected);
  assert.deepEqual(Array.from(messageLinks(raw), l => raw.slice(l.start,l.end)),expected);
  for (const local of [lan,extra,'http://router/','http://printer.local/path','http://10.0.0.1/','http://example.com:81/']) assert.equal(messageLinks(local)[0].previewable,false);
  const balanced = 'https://example.test/ref_(a)'; assert.equal(messageLinks(`(${balanced}).`)[0].href,balanced);
  for (const unsafe of ['javascript:alert(1)','data:text/html,x','ftp://example.test','//example.test',`prefix${watch}`,`(see:${repo})`,
    `https://user:pw@youtu.be/${id}`,`https://@youtu.be/${id}`,`https://youtu.be\\@example.test/${id}`,
    'https://github.com@elsewhere.test/a/b','https:///example.test','https://:443','https://example.test:99999/a',
    'https://example.test/<bad>','https://example.test/a\x00b','https://example.test/a\u202eb','https://elsewhere.test/"onclick="oops']) assert.equal(messageLinks(unsafe).length,0,unsafe);
});

test('limits token length, scan size, anchors, image dimensions and actual streamed bytes', async () => {
  const limit = 'https://example.test/'.padEnd(4096,'a'); assert.equal(messageLinks(limit)[0].href,limit);
  assert.deepEqual(Array.from(messageLinks(`${limit}a ${site}`), l => l.href),[site]);
  assert.equal(messageLinks(site.padEnd(65536)).length,1); assert.equal(messageLinks(site.padEnd(65537)).length,0);
  assert.equal(messageLinks(Array(65).fill(site).join(' ')).length,64);
  const res = (data,headers={}) => new Response(data,{headers:{'content-type':'image/jpeg',...headers}});
  assert.equal((await thumbnailJPEG(res(jpeg))).size,jpeg.length);
  await assert.rejects(thumbnailJPEG(res(jpeg,{'content-length':'524289'})));
  const chunk = new Uint8Array(300000), stream = new ReadableStream({start(c){c.enqueue(chunk); c.enqueue(chunk); c.close();}});
  await assert.rejects(thumbnailJPEG(res(stream)),/too large/);
  await assert.rejects(thumbnailJPEG(res(jpeg,{'content-type':'text/html'}))); await assert.rejects(thumbnailJPEG(res('not JPEG')));
  const image = (type,data) => sitePreviewImage({type,data});
  assert.equal(image('image/png',png.toString('base64')).size,png.length);
  const exact = Buffer.alloc(256*1024); jpeg.copy(exact); assert.equal(image('image/jpeg',exact.toString('base64')).size,exact.length);
  assert.throws(()=>image('image/jpeg',Buffer.concat([exact,Buffer.from([1])]).toString('base64')));
  assert.throws(()=>image('image/png','A'.repeat(400000))); assert.throws(()=>image('image/jpeg',png.toString('base64')));
  assert.throws(()=>image('image/svg+xml',png.toString('base64'))); assert.throws(()=>image('image/png',png.toString('base64')+'\n'));
  const huge = Buffer.from(png); huge.writeUInt32BE(33000,16); assert.throws(()=>image('image/png',huge.toString('base64')));
});

test('address-only fields are never information; one invalid field cannot erase a useful sibling', () => {
  for (const url of [site,video,repo]) {
    const [link] = messageLinks(url);
    for (const title of [link.href,' EXAMPLE.ORG/ ','www.example.com?item=1','https://another.example/path?x#f',link.repo,link.id,link.id && `Watch ${id} on YouTube`]) {
      assert.equal(previewDetails({title},link).title,'');
    }
  }
  assert.equal(previewDetails({title:home,description:'The schedule',image:{data:'oops'}},messageLinks(home)[0]).description,'The schedule');
});

const mixed = `Crossing notes:\n(${site}), ${repo}\nand ${video}`;
const title = 'A morning crossing', guide = 'Harbor visitor guide';
const published = url => url === site ? {title:guide, description:'Board at the east pier.', image:{type:'image/png',data:png.subarray(0,24).toString('base64')}} :
  url === repo ? {title:'Some-Owner/.github',description:'Schedules and shore maps'} : {title};
async function fixture(t, {texts=[mixed], before, onPreview, onExternal, origin='http://localhost', hasTouch=false, viewport={width:1280,height:900}}={}) {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM}); t.after(()=>browser.close());
  const page = await browser.newPage({viewport, hasTouch}), previews = [], external = [], errors = [];
  page.setDefaultTimeout(6000); page.on('pageerror',e=>errors.push(e.message)); t.after(()=>assert.deepEqual(errors,[]));
  await page.addInitScript(() => {
    document.execCommand = cmd => { if (cmd !== 'copy') return false; document.body.dataset.copied=document.activeElement.value; return true; };
    const record = (key, value) => { document.body.dataset[key] = JSON.stringify([...JSON.parse(document.body.dataset[key] || '[]'), value]); };
    const revoke=URL.revokeObjectURL; URL.revokeObjectURL=url=>{ record('revoked',url); revoke.call(URL,url); };
    const fetch=window.fetch;
    window.fetch=(url,opts)=>{
      if (url.endsWith('/link-preview') || url.startsWith('https://')) {
        const token=opts.body ? JSON.parse(opts.body).url : url;
        opts.signal.addEventListener('abort',()=>record('aborts',token),{once:true});
        if (!opts.body) { const {mode,credentials,redirect,referrerPolicy,cache}=opts; document.body.dataset.externalOptions=JSON.stringify({mode,credentials,redirect,referrerPolicy,cache}); }
      }
      return fetch(url,opts);
    };
  });
  if (before) await page.addInitScript(before);
  await page.context().route('**/*', async route=>{
    const req=route.request(), url=new URL(req.url()), p=url.pathname;
    if (url.origin !== origin) {
      external.push(req.url());
      if (onExternal) return onExternal(route);
      if (url.href===thumbnail) return route.fulfill(jpgResponse);
      errors.push(`Unexpected external request: ${url.href}`); return route.abort();
    }
    if (p==='/api/v1/server/storage' && req.method()==='GET') return route.fulfill({status:404});
    if (p==='/api/v1/access') return route.fulfill({json:{password_required:false}});
    if (p==='/api/v1/access/join' || p==='/api/v1/session') return route.fulfill({json:{token:'test-secret',device:{name:'PC'}}});
    if (p==='/api/v1/messages') {
      const messages=texts.map((text,i)=>({kind:'text',id:String(i),sequence:i+1,text,sender_name:'Peer',created_at:'2026-11-01T12:00:00Z'}));
      return route.fulfill({json:{messages:url.searchParams.get('after')==='0'?messages:[],next_cursor:messages.length,next_edit_cursor:0}});
    }
    if (p.endsWith('/link-preview')) {
      assert.equal(req.method(),'POST'); assert.equal(req.headers().authorization,'Bearer test-secret');
      const {url}=req.postDataJSON(); assert.deepEqual(req.postDataJSON(),{url}); previews.push([p,url]);
      return onPreview ? onPreview(route,url,previews.length) : route.fulfill({json:published(url)});
    }
    if (p==='/api/v1/messages/0/text' && req.method()==='PUT') return route.fulfill({json:{kind:'text',id:'0',edit_sequence:1,text:req.postDataJSON().text}});
    if (p==='/api/v1/messages/0' && req.method()==='DELETE') return route.fulfill({json:{retracted_id:'0'}});
    if (p==='/api/v1/settings/access') return route.fulfill({json:{password_required:false}});
    if (p.startsWith('/api/')) { errors.push(p); return route.abort(); }
    const headers=p==='/'?{'referrer-policy':'no-referrer','content-security-policy':"default-src 'self'; img-src 'self' data: blob:; connect-src 'self' https://i.ytimg.com; frame-src https://www.youtube-nocookie.com/embed/; object-src 'none'"}:{};
    return route.fulfill({headers,path:path.join(__dirname,'assets',p==='/'?'index.html':p)});
  });
  await page.goto(`${origin}/`); const row=page.locator('#messages article').first(); await row.waitFor({state:'attached'});
  return {page,row,previews,external};
}
const recorded = async (page,key) => JSON.parse(await page.locator('body').getAttribute(`data-${key}`) || '[]');
const frame = page => page.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r))));
const details = (row,text) => row.locator('.link-preview').getByText(text,{exact:true}).waitFor();
const urls = previews=>previews.map(([,url])=>url);
const capture = async (page,name) => { if (process.env.FERRY_PREVIEW_CAPTURES) await page.screenshot({path:path.join(process.env.FERRY_PREVIEW_CAPTURES,name)}); };

async function sailboatThumbnail(route) {
  const data = await route.request().frame().page().evaluate(() => {
    // Fictional thumbnail drawn locally. No personal photos or publisher requests.
    const c = document.createElement('canvas'); c.width = 240; c.height = 135;
    const g = c.getContext('2d'); g.fillStyle = '#b4d6db'; g.fillRect(0, 0, 240, 135);
    g.fillStyle = '#ffdfae'; g.beginPath(); g.arc(56, 40, 17, 0, 2*Math.PI); g.fill();
    g.fillStyle = '#537e89'; g.fillRect(0, 90, 240, 45);
    g.fillStyle = '#f8f1e5'; g.beginPath(); g.moveTo(143, 29); g.lineTo(143, 89); g.lineTo(102, 89); g.fill();
    g.fillStyle = '#37515e'; g.beginPath(); g.moveTo(96, 93); g.lineTo(160, 93); g.lineTo(150, 102); g.lineTo(106, 102); g.fill();
    return c.toDataURL('image/jpeg').split(',')[1];
  });
  return route.fulfill({...jpgResponse, body:Buffer.from(data,'base64')});
}

test('three mixed links automatically show only independent useful details at 320px; serial metadata and exact navigation', async t=>{
  let release, headers;
  const held=new Promise(resolve=>{release=resolve;});
  const {page,row,previews,external}=await fixture(t,{viewport:{width:320,height:880},async onPreview(route,url,n){
    if (n===1) await held;
    return route.fulfill({json:published(url)});
  }, async onExternal(route) {
    headers = await route.request().allHeaders();
    return sailboatThumbnail(route);
  }});
  const image=row.locator('img'); await image.waitFor();
  assert.ok(await image.evaluate(i=>i.complete && i.naturalWidth===240));
  assert.equal(await row.locator('.link-preview:visible').count(),1); assert.deepEqual(urls(previews),[site]);
  release(); await details(row,title); await details(row,guide); await details(row,'Schedules and shore maps');
  assert.deepEqual(urls(previews),[site,repo,video]); assert.ok(previews.every(([path])=>path==='/api/v1/messages/0/link-preview'));
  assert.equal(await row.locator('.link-preview img').count(),1); // Malformed site PNG passed the header check, not decode.
  assert.equal(await row.locator('.message-text').textContent(),mixed);
  assert.deepEqual(await row.locator('a').allTextContents(),[site,repo,video,title]);
  assert.deepEqual(await row.locator('a').evaluateAll(as=>as.map(a=>a.getAttribute('href'))),[site,repo,video,video]);
  assert.ok(await row.locator('a').evaluateAll(as=>as.every(a=>a.target==='_blank' && a.relList.contains('noreferrer') && a.relList.contains('noopener'))));
  assert.equal(await row.locator('.message-body :is(button:not(.youtube-play),input,[role=button],iframe)').count(),0);
  assert.equal(await row.locator('.youtube-play > img').count(),1);
  assert.deepEqual(await recorded(page,'external-options'),{mode:'cors',credentials:'omit',redirect:'error',referrerPolicy:'no-referrer',cache:'no-store'});
  for (const h of ['authorization','cookie','referer']) assert.equal(headers[h],undefined);
  assert.ok(await row.locator('.message-body *').evaluateAll(els=>els.every(e=>e.getBoundingClientRect().right<=innerWidth)));
  await capture(page,'mixed-320.png');
  await clickMessageAction(row,'Copy'); assert.equal(await page.locator('body').getAttribute('data-copied'),mixed);
  const blob=await image.getAttribute('src'); await page.locator('#settings-button').click(); assert.ok((await recorded(page,'revoked')).includes(blob));
  await page.locator('#timeline-button').click(); await details(row,title); await image.waitFor(); assert.deepEqual(urls(previews),[site,repo,video]); assert.deepEqual(external,[thumbnail]);
});

test('ordinary links sharing a path keep distinct full-token results: image only, missing and host only', async t => {
  const tokens = ['map', 'missing', 'empty'].map(fragment => `https://example.org/guide#${fragment}`);
  const replies = [{json:{image:{type:'image/png',data:png.toString('base64')}}},
    {status:422, json:{}}, {json:{title:'example.org',description:'https://example.org/guide'}}];
  const {page,row,previews,external} = await fixture(t, {texts:[tokens.join('\n')], onPreview(route,url) {
    return route.fulfill(replies[tokens.indexOf(url)]);
  }});
  const image = row.locator('img'); await image.waitFor();
  assert.ok(await image.evaluate(i=>i.src.startsWith('blob:') && i.naturalWidth===1));
  await page.waitForFunction(()=>performance.getEntriesByType('resource').filter(e=>e.name.endsWith('/link-preview')).length===3);
  assert.deepEqual(await row.locator('a').allTextContents(), tokens);
  assert.equal(await row.locator('.message-body').innerText(), tokens.join('\n'));
  assert.equal(await row.locator('.message-body :is(input,button,[role=status],[aria-busy])').count(), 0);
  assert.equal(await row.locator('.link-preview:visible').count(), 1);
  assert.ok(await row.locator('.link-preview:empty').evaluateAll(els=>els.length===2 && els.every(el=>el.getClientRects().length===0)));
  await page.locator('#settings-button').click(); await page.locator('#timeline-button').click(); await image.waitFor();
  assert.deepEqual(urls(previews), tokens); assert.deepEqual(external, []);
});

test('YouTube title only, thumbnail only, both or neither; misses and redirects remain quiet on repaint', async t=>{
  const ids=['fixtureABCA','fixtureABCB','fixtureABCC','fixtureABCD'];
  const texts=ids.map(id=>`https://youtu.be/${id}`);
  const {page,previews,external}=await fixture(t,{texts,viewport:{width:1280,height:1500},onPreview:(route,url)=>route.fulfill({json:{title:[texts[0],texts[2]].includes(url)?title:watch}}),
    onExternal:route=>route.fulfill(/fixtureABC[BC]\//.test(route.request().url())?jpgResponse:{status:302,headers:{location:'https://i.ytimg.com/unfollowed','access-control-allow-origin':'*'}})});
  const rows=page.locator('#messages article');
  async function check(){
    for (const [i,url] of texts.entries()) {
      const row=rows.nth(i), img=row.locator('img'); if (i<3 && i!==1) await details(row,title); if (i===1 || i===2) await img.waitFor();
      const hasTitle = i === 0 || i === 2;
      assert.deepEqual(await row.locator('a').allTextContents(), hasTitle ? [url,title] : [url]);
      if (hasTitle) assert.equal(await row.getByRole('link',{name:title,exact:true}).getAttribute('href'),url);
      assert.equal(await row.locator('strong').count(),+hasTitle); assert.equal(await img.count(),+(i===1 || i===2));
    }
    assert.equal(await rows.last().locator('.link-preview:visible').count(),0);
    assert.equal(await rows.last().locator('.message-body').evaluate(b=>b.scrollHeight-b.querySelector('p').offsetHeight),16);
  }
  await check(); await page.locator('#settings-button').click(); await page.locator('#timeline-button').click(); await check();
  assert.deepEqual(urls(previews),texts); assert.deepEqual(external,ids.map(i=>thumbnail.replace(id,i)));
});

test('card cap and opt-outs: original links still open exactly; saved video off disables both requests but not ordinary sites', async t=>{
  const fourth='https://example.net/fourth';
  const raw=`${site} ${site} ${fourth} ${repo} ${video} ${extra} ${lan}`;
  const {page,row,previews,external}=await fixture(t,{texts:[raw],before:()=>{if (!localStorage.getItem('ferry_device_token')) localStorage.setItem('ferry.web.v1.links','"address"');},
    onExternal:route=>route.request().url()===thumbnail?route.fulfill(jpgResponse):route.fulfill({body:'Mock destination'})});
  await frame(page); assert.deepEqual(previews,[]); assert.deepEqual(external,[]); assert.equal(await row.locator('.link-preview').count(),0);
  const opened=page.waitForEvent('popup'); await row.getByRole('link',{name:video,exact:true}).click(); const popup=await opened; await popup.waitForLoadState();
  assert.equal(popup.url(),video); assert.deepEqual(await popup.evaluate(()=>[window.opener,document.referrer]),[null,'']); await popup.close();
  await page.locator('#settings-button').click(); const toggle=page.getByLabel('Show YouTube video previews'); assert.ok(await toggle.isChecked()); assert.ok(await toggle.isDisabled());
  await page.locator('#links').selectOption('card'); await page.locator('#timeline-button').click(); await details(row,title); await row.locator('img').waitFor();
  const titlePopup = page.waitForEvent('popup'); await row.getByRole('link',{name:title,exact:true}).press('Enter');
  const destination = await titlePopup; await destination.waitForLoadState();
  assert.equal(destination.url(),video); assert.deepEqual(await destination.evaluate(()=>[window.opener,document.referrer]),[null,'']);
  await destination.close();
  assert.deepEqual(urls(previews),[site,repo,video]); await page.locator('#settings-button').click(); await toggle.uncheck(); await page.reload();
  await details(row,'Schedules and shore maps'); assert.deepEqual(urls(previews),[site,repo,video,site,fourth,repo]);
  assert.equal(await row.locator('[data-provider=youtube],.message-body button').count(),0); assert.equal(await row.locator('a').last().getAttribute('href'),lan);
  await page.locator('#settings-button').click(); assert.ok(!await toggle.isChecked()); await page.locator('#links').selectOption('address'); await page.locator('#timeline-button').click();
  assert.equal(await row.locator('.link-preview').count(),0); assert.deepEqual(external,[video.split('#')[0],thumbnail,video.split('#')[0]]);
});

const embed = `https://www.youtube-nocookie.com/embed/${id}?autoplay=1&playsinline=1`;
// Four seconds of locally drawn, silent VP9 (240x136, a sailboat crossing).
// No player SDK or media fetch: the intercepted frame contains the entire clip.
const clip = readFileSync(path.join(__dirname,'testdata','crossing.webm')).toString('base64');
const offlinePlayer = {contentType:'text/html', body:`<!doctype html><title>Controlled player</title>
  <style>*{margin:0} video{display:block;width:100vw;height:100vh;background:#111}</style>
  <video autoplay playsinline controls loop src="data:video/webm;base64,${clip}"></video>`};

test('one gesture on the actual poster plays inline on LAN HTTP; scroll, navigation and lock destroy rather than resume it', async t => {
  const origin = 'http://192.168.42.17:7373';
  const description = 'A quiet morning on the harbor route, from the first light at the east pier to the last sail on the far shore. Filmed from the deck as the tide came in.';
  let playerHeaders;
  const {page,row,external} = await fixture(t, {origin, hasTouch:true, viewport:{width:960,height:660}, texts:[`Harbor film\n${video}`],
    onPreview:route => route.fulfill({json:{title, description, image:null}}),
    async onExternal(route) {
      if (route.request().url() === thumbnail) return sailboatThumbnail(route);
      assert.equal(route.request().url(), embed); assert.equal(route.request().method(), 'GET');
      playerHeaders = await route.request().allHeaders(); return route.fulfill(offlinePlayer);
    }});
  await page.evaluate(() => history.replaceState({}, '', '/private/timeline?note=private#private'));
  assert.equal(await page.evaluate(() => isSecureContext), false);
  const button = row.getByRole('button',{name:'Play inline on YouTube'}), poster = button.locator('img');
  const panel = row.locator('[data-provider=youtube]'), frameEl = panel.locator('iframe');
  await poster.waitFor(); await details(row,title);
  async function checkDescription(media) {
    const text = panel.getByText(description,{exact:true});
    const box = await text.boundingBox(), above = await media.boundingBox();
    const line = await text.evaluate(e=>parseFloat(getComputedStyle(e).lineHeight));
    assert.ok(box.y >= above.y + above.height - 1);
    assert.ok(Math.abs(box.height - 2*line) < 1, 'long description is visually clamped to two lines');
  }
  await checkDescription(poster);
  await button.evaluate(b=>b.click()); // A script-driven activation is not a gesture.
  assert.equal(await page.locator('iframe').count(),0); assert.deepEqual(external,[thumbnail]);
  assert.deepEqual(await row.locator('a').allTextContents(), [video,title]);
  await capture(page,'player-poster.png');
  await poster.click();
  const media = page.frameLocator('iframe').locator('video'); await media.waitFor();
  const times = await media.evaluate(async v => {
    const first = v.currentTime;
    await new Promise((resolve,reject) => {
      const timer = setTimeout(()=>reject(Error('Media never advanced after the poster click')),4000);
      function tick() {
        if (!v.paused && v.currentTime > first + 1) {clearTimeout(timer); resolve();}
        else requestAnimationFrame(tick);
      }
      tick();
    });
    return [first,v.currentTime,v.videoWidth];
  });
  assert.ok(times[1] > times[0]); assert.equal(times[2],240);
  assert.equal(playerHeaders.referer, origin+'/');
  for (const key of ['authorization','cookie']) assert.equal(playerHeaders[key],undefined);
  assert.deepEqual(await frameEl.evaluate(f => [f.src,f.referrerPolicy,[...f.sandbox],f.allow]),
    [embed,'strict-origin',['allow-scripts','allow-same-origin'],'autoplay; fullscreen']);
  assert.equal(await media.evaluate(() => document.referrer), origin+'/');
  t.diagnostic(`Offline LAN HTTP frame: Referer=${playerHeaders.referer}, video.currentTime=${times[0]} -> ${times[1]} s`);
  await checkDescription(frameEl); await capture(page,'player-playing.png');
  const firstPlayer = page.frames().find(f => f.url()===embed);
  // Make room to scroll entirely beyond the message, then return to it.
  await page.evaluate(() => {document.body.style.minHeight='220vh'; scrollTo(0,document.body.scrollHeight);});
  await frameEl.waitFor({state:'detached'}); assert.ok(firstPlayer.isDetached());
  await poster.scrollIntoViewIfNeeded(); await page.evaluate(() => document.body.style.minHeight='');
  await frame(page); assert.deepEqual(external,[thumbnail,embed]);
  await page.setViewportSize({width:320,height:660});
  await button.press('Enter'); await media.waitFor();
  const narrow = await frameEl.boundingBox();
  assert.ok(narrow.width >= 200 && narrow.height >= 200 && narrow.x + narrow.width <= 320);
  await checkDescription(frameEl);
  await page.locator('#settings-button').click(); await frameEl.waitFor({state:'detached'});
  await page.locator('#lock-new').fill('local-only'); await page.locator('#lock-save').click();
  await page.locator('#lock-status').filter({hasText:'saved'}).waitFor();
  await page.locator('#timeline-button').click(); await poster.waitFor(); assert.deepEqual(external,[thumbnail,embed,embed]);
  await poster.tap(); await media.waitFor();
  await page.evaluate(()=>{dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true})); dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true}));});
  await page.locator('#local-gate').waitFor(); assert.equal(await page.locator('iframe').count(),0);
  await page.locator('#unlock-password').fill('local-only'); await page.locator('#unlock-form button').click();
  await details(row,title); await poster.waitFor(); assert.deepEqual(external,[thumbnail,embed,embed,embed,thumbnail]);
  assert.equal(await frameEl.count(),0);
});

test('a refused frame keeps the original usable; late metadata adds the title and description without reloading the player', async t => {
  let resolve; const held = new Promise(r=>{resolve=r;});
  const {page,row,external} = await fixture(t,{texts:[video], async onPreview(route){await held; return route.fulfill({json:{title,description:'Westbound sailing.'}});},
    onExternal(route) {
      const url = route.request().url();
      if (url === thumbnail) return route.fulfill(jpgResponse);
      if (url === embed) return route.fulfill({headers:{'content-security-policy':"frame-ancestors 'none'"},contentType:'text/html',body:'Embedding disabled'});
      assert.equal(url, video.split('#')[0]); return route.fulfill({contentType:'text/html',body:'Original video'});
    }});
  const refused = page.waitForResponse(embed);
  await row.locator('button > img').click(); await refused;
  assert.deepEqual(await row.locator('a').allTextContents(), [video]);
  resolve(); await details(row,title); await details(row,'Westbound sailing.');
  assert.deepEqual(await row.locator('a').allTextContents(),[video,title]);
  assert.equal(await row.locator('iframe + span').innerText(),'Westbound sailing.');
  const opened = page.waitForEvent('popup'); await row.getByRole('link',{name:title,exact:true}).click();
  const destination = await opened; await destination.waitForLoadState();
  assert.equal(destination.url(),video); assert.deepEqual(await destination.evaluate(()=>[window.opener,document.referrer]),[null,'']);
  assert.deepEqual(external,[thumbnail,embed,video.split('#')[0]]);
});

test('offscreen source anchors are not fetched; background and hidden views cancel the visible queue; failures do not loop', async t=>{
  const visible='https://example.org/visible', raw=`${site}\n${'spacer\n'.repeat(150)}${visible} ${repo}`;
  let release, started; const held=new Promise(r=>{release=r;}), pending=new Promise(r=>{started=r;});
  const {page,row,previews}=await fixture(t,{texts:[raw],before:()=>Object.defineProperty(document,'hidden',{get:()=>!document.documentElement.hasAttribute('data-foreground')}),
    onPreview:async (route,url)=>{if (url===visible) { started(); await held; } return route.fulfill(url===site?{status:404}:{json:{title:'New details'}});}});
  const foreground=v=>page.evaluate(v=>{document.documentElement.toggleAttribute('data-foreground',v); document.dispatchEvent(new Event('visibilitychange'));},v);
  const a=row.locator('a'); await a.last().scrollIntoViewIfNeeded(); await frame(page); assert.deepEqual(previews,[]);
  await foreground(true); await pending; assert.deepEqual(urls(previews),[visible]);
  await foreground(false); assert.deepEqual(await recorded(page,'aborts'),[visible]); release();
  await page.locator('#settings-button').click(); await foreground(true); await frame(page); assert.deepEqual(urls(previews),[visible]);
  await page.locator('#timeline-button').click(); await a.last().scrollIntoViewIfNeeded(); await details(row,'New details');
  const miss=page.waitForResponse('**/link-preview'); await a.first().scrollIntoViewIfNeeded(); await miss; await frame(page);
  await a.last().scrollIntoViewIfNeeded(); await frame(page); await a.first().scrollIntoViewIfNeeded(); await frame(page);
  assert.deepEqual(urls(previews),[visible,repo,site]);
});

test('session loss clears successful metadata and aborts the independent thumbnail before rejoining', async t => {
  let expire, finishThumbnail;
  const expired = new Promise(resolve => { expire = resolve; });
  const held = new Promise(resolve => { finishThumbnail = resolve; });
  const {page,row,previews,external} = await fixture(t, {texts:[`${site} ${video}`], async onPreview(route,url,n) {
    if (n === 2) { await expired; return route.fulfill({status:401}); }
    return route.fulfill({json:{title:n === 1 ? 'Previous session' : url === site ? 'New session' : title}});
  }, async onExternal(route) { await held; return route.fulfill(jpgResponse); }});
  await details(row,'Previous session'); await page.locator('body[data-external-options]').waitFor({state:'attached'});
  expire(); await page.locator('#access-error').filter({hasText:'no longer connected'}).waitFor();
  assert.equal(await row.count(),0); assert.ok((await recorded(page,'aborts')).includes(thumbnail));
  finishThumbnail(); await page.getByRole('button',{name:'Enter Ferry'}).click();
  await details(row,'New session'); await details(row,title); await row.locator('img').waitFor();
  assert.deepEqual(urls(previews),[site,video,site,video]); assert.deepEqual(external,[thumbnail,thumbnail]);
  assert.equal(await row.getByText('Previous session').count(),0);
});

test('an edit cancels both lanes; recall disposes the image and unlock admits only fresh results', async t=>{
  let release, releaseThumb; const held=new Promise(r=>{release=r;}), cdn=new Promise(r=>{releaseThumb=r;});
  const {page,row,previews}=await fixture(t,{texts:[`${video} ${site}`],async onPreview(route,url,n){if (n===1) await held; return route.fulfill({json:{title:n===1?'Obsolete':title}});},
    async onExternal(route){if (route.request().url() === embed) return route.fulfill(offlinePlayer); await cdn; return route.fulfill(jpgResponse);}});
  await page.locator('body[data-external-options]').waitFor({state:'attached'}); await frame(page);
  await clickMessageAction(row,'Edit'); await row.getByLabel('Edit message').fill(`Updated: ${video}`); await row.getByRole('button',{name:'Save',exact:true}).click();
  await row.locator('.message-text').filter({hasText:'Updated:'}).waitFor(); release(); releaseThumb(); await details(row,title); await row.locator('img').waitFor();
  assert.ok((await recorded(page,'aborts')).includes(thumbnail)); assert.deepEqual(urls(previews),[video,video]);
  assert.equal(await row.getByText('Obsolete').count(),0); assert.deepEqual(await row.locator('a').allTextContents(),[video,title]);
  const blob=await row.locator('img').getAttribute('src'); await row.locator('img').click();
  await page.frameLocator('iframe').locator('video').waitFor(); const playing = page.frames().find(f=>f.url()===embed);
  await Promise.all([decideConfirmation(page), clickMessageAction(row,'Delete')]); await row.waitFor({state:'detached'});
  assert.ok(playing.isDetached());
  assert.ok((await recorded(page,'revoked')).includes(blob));
  await page.locator('#settings-button').click(); await page.locator('#lock-new').fill('local-only'); await page.locator('#lock-save').click(); await page.locator('#lock-status').filter({hasText:'saved'}).waitFor();
  await page.evaluate(()=>{dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true})); dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true}));});
  await page.locator('#local-gate').waitFor(); assert.equal(await page.locator('.link-preview').count(),0); assert.deepEqual(urls(previews),[video,video]);
  await page.locator('#unlock-password').fill('local-only'); await page.locator('#unlock-form button').click(); await row.getByText(title,{exact:true}).first().waitFor();
  assert.deepEqual(urls(previews).slice(0,3),[video,video,video]);
});
