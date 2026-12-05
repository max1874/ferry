// Real packaged-server journey with all publisher responses intercepted locally.
const {test}=require('node:test');
const assert=require('node:assert/strict');
const path=require('node:path');
const {startFixture,sendText}=require('./web-test-fixture.cjs');
const {openView}=require('../internal/webui/test-actions.cjs');
const row=(page,text)=>page.locator('#messages article.message').filter({hasText:text});

test('link previews stay off until explicit opt-in and retain one original link per token', async t => {
  const video = 'https://youtu.be/jNQXAC9IVRw?t=12#pier';
  const thumbnail = 'https://i.ytimg.com/vi/jNQXAC9IVRw/hqdefault.jpg';
  const repo = 'https://github.com/example/harbor#readme', site = 'https://example.org/pier';
  const embed = 'https://www.youtube-nocookie.com/embed/jNQXAC9IVRw?autoplay=1&playsinline=1';
  const titles = new Map([[repo, 'Harbor notebook'], [site, 'Visitor guide'], [video, 'Sunrise at the pier']]);
  const external = [];
  const {page, peer, errors, previewRequests} = await startFixture(t, route => {
    external.push(route.request());
    if (route.request().url() === embed) return route.fulfill({contentType:'text/html', body:'<p>Offline player</p>'});
    if (route.request().url() !== thumbnail) return route.abort();
    return route.fulfill({status: 200, headers: {'content-type': 'image/jpeg', 'access-control-allow-origin': '*'},
      body: Buffer.from('/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAACAAIDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAb/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFQEBAQAAAAAAAAAAAAAAAAAABQf/xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oADAMBAAIRAxEAPwCfAGqc/9k=', 'base64')
    });
  }, route => route.fulfill({json:{title:titles.get(route.request().postDataJSON().url)}}));
  const raw = `Day trip:\n${site}\n${repo}\n${video}`;
  await sendText(page, raw);
  await row(peer, video).waitFor();
  for (const client of [page, peer]) {
    await client.bringToFront();
    await client.waitForResponse(r => new URL(r.url()).pathname.endsWith('/messages') && new URL(r.url()).searchParams.has('after'));
    assert.equal(await row(client,video).locator('ferry-link-preview').count(), 0);
  }
  assert.equal(previewRequests.length,0,'Address-only default makes no server lookup');
  assert.equal(external.length,0,'YouTube thumbnails and players are off by default');
  // One device turns previews on for the whole server; the other reads it in Settings.
  await openView(page,'settings');
  assert.equal(await page.locator('#link-previews').isChecked(),false);
  assert.ok(await page.locator('#auto-youtube-thumbnails').isDisabled(),'YouTube waits for the server switch');
  assert.match(await page.locator('#preview-note').textContent(),/Applies to every device on this server.*links sent from any device/);
  await page.locator('#link-previews').check();
  await page.locator('#link-previews-status').filter({hasText:'On for every device on this server.'}).waitFor();
  for (const client of [page, peer]) {
    if (client === peer) await openView(client,'settings');
    await client.locator('#link-previews:checked').waitFor();
    assert.equal(await client.locator('#auto-youtube-thumbnails').isChecked(),false,'YouTube remains a separate choice');
    await client.locator('#auto-youtube-thumbnails').check();
    await client.locator('#timeline-button').click();
  }
  for (const client of [page, peer]) {
    const image = row(client, video).locator('.link-thumbnail');
    await image.waitFor(); // No click on either client.
    assert.ok(await image.evaluate(img => img.complete && img.naturalWidth === 2 && img.src.startsWith('blob:')));
    const card = row(client, video);
    for (const text of titles.values()) await card.getByText(text, {exact:true}).waitFor();
    assert.equal(await card.locator('.message-text').textContent(), raw);
    assert.deepEqual(await card.locator('a').evaluateAll(as => as.map(a=>[a.textContent, a.getAttribute('href')])),
      [[site,site], [repo,repo], [video,video], [titles.get(site),site], [titles.get(repo),repo], [titles.get(video),video]]);
    assert.equal(await card.locator('.message-body :is(button:not(.youtube-play),input,iframe)').count(), 0);
    assert.equal(await card.locator('button.youtube-play > img').count(), 1);
    assert.deepEqual(previewRequests.filter(r=>r.frame().page()===client).map(r=>r.postDataJSON().url), [site,repo,video]);
    const requests = external.filter(r => r.frame().page() === client);
    assert.deepEqual(requests.map(r => r.url()), [thumbnail]);
    const headers = await requests[0].allHeaders();
    for (const header of ['authorization', 'cookie', 'referer']) assert.equal(headers[header], undefined);
  }
  if (process.env.FERRY_SCREENSHOTS) await peer.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'link-cards.png')});
  // The real handler's CSP admits this player without opening script-src or connect-src.
  await row(page,video).getByRole('button',{name:'Play inline on YouTube'}).press('Space');
  await page.frameLocator('iframe').getByText('Offline player').waitFor();
  assert.equal(await peer.locator('iframe').count(), 0);
  assert.deepEqual(errors, []);
});
