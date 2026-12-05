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
const {messageLinks, thumbnailJPEG, sitePreviewImage, previewDetails, previewIdentity, dismissedPreviewIdentities} = vm.runInNewContext(
  ['preview-bytes.js', 'raster-header.js', 'link-preview.js', 'site-preview.js'].map(file => readFileSync(path.join(__dirname, 'assets', file), 'utf8')).join('\n') +
  '\n;({messageLinks, thumbnailJPEG, sitePreviewImage, previewDetails, previewIdentity, dismissedPreviewIdentities})', {HTMLElement:class {}, customElements:{define() {}}, URL, Blob, Uint8Array, atob, btoa});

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


test('dismissed provider cards stay dismissed for equivalent links without silencing distinct pages', () => {
  const sameVideo = [video, watch, 'https://m.youtube.com/shorts/' + id + '?feature=share'];
  const identities = dismissedPreviewIdentities({dismissed_previews:[video]});
  for (const raw of sameVideo) assert.ok(identities.has(previewIdentity(messageLinks(raw)[0])), raw);
  assert.ok(!identities.has(previewIdentity(messageLinks('https://youtu.be/abcdefghijk')[0])));
  const github = dismissedPreviewIdentities({dismissed_previews:[repo]});
  assert.ok(github.has(previewIdentity(messageLinks('https://github.com/some-owner/.github')[0])));
  assert.ok(!github.has(previewIdentity(messageLinks('https://github.com/some-owner/.github/issues/5')[0])));
  const ordinary = dismissedPreviewIdentities({dismissed_previews:['https://example.org/one']});
  assert.ok(!ordinary.has(previewIdentity(messageLinks('https://example.org/two')[0])));
});
