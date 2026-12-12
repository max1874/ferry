// Invoked by web-local-ai.test.cjs against the packaged loopback server and
// isolated Chromium profiles. Only the connector and its two files are fixtures.
const {test} = require('node:test');
const {openChatView} = require('../internal/webui/test-actions.cjs');
const assert = require('node:assert/strict');
const {readFile} = require('node:fs/promises');

module.exports = ({enable,sendTurn,call,ok}) => test('artifact-only result: replace and consume a grouped file keyboard without replacing the original', async t => {
  const {page,peer,id,root,origin,device,claim,result,artifactResult,post,errors} = await enable(t,true);
  await page.setViewportSize({width:390,height:780}); await page.locator('#timeline-switcher').waitFor();
  await sendTurn(page,root,'Two small fixture files, please.'); const leased = await claim();
  // The server validates PNG chunk checksums before generating the thumbnail.
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII=','base64');
  const keys = label => [[{text:label,prompt:`Private follow-up: ${label}`}]];
  const {message_id} = await artifactResult(leased,[{name:'fixture.png',type:'image/png',bytes:png},
    {name:'sibling.txt',type:'text/plain',bytes:'sibling'}],keys('Original choice'));
  const tile = `article[data-message-id="${message_id}"]`, file = page.locator('#messages '+tile);
  const choice = name => file.getByRole('button',{name,exact:true});
  const sent = []; page.on('request',r=>{if(r.method()==='POST' && new URL(r.url()).pathname===root+'/interactions') sent.push(r.postDataJSON());});
  await choice('Original choice').waitFor(); const stale = await choice('Original choice').elementHandle();
  // The collapsed image row may be virtualized; its canonical group remains.
  const batchID = await page.locator('#messages details.file-batch').filter({has:page.locator(tile)}).getAttribute('data-batch-id');
  assert.match(batchID,/^[a-f0-9]{32}$/);
  const batch = page.locator(`#messages details.file-batch[data-batch-id="${batchID}"]`);
  assert.equal(await batch.locator('article').count(),2); assert.equal(await batch.locator('.reply-keyboard').count(),1);
  assert.ok(await file.locator('.message-head > span:not(.message-source-icon)').filter({hasText:'Agent'}).isVisible());
  await batch.locator('summary').click(); assert.equal(await batch.evaluate(group => group.open),false);
  assert.ok(await choice('Original choice').isHidden()); await stale.evaluate(b=>b.click());
  await batch.locator('summary').click(); await choice('Original choice').waitFor();
  await page.locator('#text').fill('local draft'); assert.ok(await choice('Original choice').isDisabled());
  await page.locator('#text').fill('');

  // Reparent the row, then replace its image body via the actual preferences.
  await page.locator('#settings-button').click(); await page.locator('#group-files').uncheck(); await page.locator('#images').selectOption('tap');
  await page.locator('#timeline-button').click(); assert.equal(await batch.count(),0); await choice('Original choice').waitFor();
  const downloading = page.waitForEvent('download'); await file.locator('.file-card').click();
  const downloaded = await downloading; assert.equal(downloaded.suggestedFilename(),'fixture.png'); assert.deepEqual(await readFile(await downloaded.path()),png);
  await file.getByRole('button',{name:'Preview image'}).click();
  const preview = file.locator('.message-image:not(.is-loading) img'); await preview.waitFor();
  assert.deepEqual(await preview.evaluate(image => [image.naturalWidth,image.naturalHeight]),[1,1]);
  assert.ok(await choice('Original choice').isVisible());
  await page.locator('#settings-button').click(); await page.locator('#group-files').check(); await page.locator('#timeline-button').click();
  await batch.locator('.batch-photos .reply-keyboard').waitFor();
  await peer.goto(new URL(`/?timeline=${id}`,origin).href); await peer.locator('#messages '+tile).waitFor();
  // The keyboard belongs to the shared timeline: any joined device may use it.
  await peer.locator('#messages .reply-keyboard').waitFor(); assert.equal(await peer.locator('#messages .reply-keyboard').count(),1);
  await claim();

  // Only the managed chat owns controls. Even while this same file is mounted
  // in Favorites, its menu edit is metadata, not an edit to the file content.
  ok(await call(origin,device,root+'/messages/'+message_id+'/favorite','PUT',{favorite:true}),200);
  await openChatView(page, 'favorites'); const saved = page.locator('#favorites-results '+tile); await saved.waitFor();
  assert.equal(await saved.locator('.reply-keyboard').count(),0);
  const chatEdit = page.waitForResponse(async r=>new URL(r.url()).pathname===root+'/messages' &&
    (await r.json()).edited_messages?.some(m=>m.id===message_id && m.reply_markup?.inline_keyboard[0][0].text==='Updated choice'));
  const edit = await post('menu',{generation:leased.generation,message_id,expected_edit_sequence:0,inline_keyboard:keys('Updated choice')});
  assert.ok(ok(edit,200).edit_sequence>0);
  await chatEdit; assert.ok(await saved.locator('.file-card').isVisible());
  const outdated = await post('menu',{generation:leased.generation,message_id,expected_edit_sequence:0,inline_keyboard:keys('Invalid overwrite')});
  assert.equal(outdated.status,409);
  await openChatView(page, 'search'); await page.locator('#search-query').fill('fixture.png'); await page.locator('#search-submit').click();
  await page.locator('#search-results '+tile).waitFor(); assert.equal(await page.locator('#search-results .reply-keyboard').count(),0);
  await page.locator('#timeline-button').click(); await choice('Updated choice').waitFor(); assert.equal(await choice('Original choice').count(),0);
  await stale.evaluate(b=>b.click()); assert.equal((await claim()).job,null); assert.deepEqual(sent,[]);

  // A category is a search projection, not another composer. Neither its
  // file IDs nor the hidden chat's controls can admit a turn or extend a queue.
  const selector = page.locator('#timeline-filter'), filtered = page.locator('#timeline-filter-results');
  const writes = [];
  page.on('request',r=>{if (!['GET','HEAD'].includes(r.method())) writes.push(new URL(r.url()).pathname);});
  const hiddenChoice = await choice('Updated choice').elementHandle();
  await page.locator('#file').setInputFiles({name:'local-only.txt',mimeType:'text/plain',buffer:Buffer.from('draft')});
  await page.locator('#text').fill('/stop');
  const response = page.waitForResponse(r=>new URL(r.url()).pathname===root+'/search' && new URL(r.url()).searchParams.get('kind')==='media');
  await selector.click(); await page.locator('#timeline-filter-menu [data-value="media"]').click(); await page.keyboard.press('Escape'); await filtered.locator(tile).waitFor();
  const hits = (await (await response).json()).messages;
  assert.deepEqual(hits.map(m=>m.id),[message_id]); assert.ok(!Object.hasOwn(hits[0],'reply_markup'));
  assert.equal(await filtered.locator('.reply-keyboard, .file-batch').count(),0);
  assert.equal(await filtered.locator('.message-actions').count(),1);
  assert.ok(await filtered.locator('.message-actions').isHidden(), 'Result actions require an explicit context gesture');
  assert.ok(await page.locator('#composer').isHidden());
  await hiddenChoice.evaluate(b=>b.click());
  await filtered.evaluate(el=>{const dt=new DataTransfer(); dt.items.add(new File(['dropped'],'ignored.txt'));
    el.dispatchEvent(new DragEvent('drop',{bubbles:true,cancelable:true,dataTransfer:dt}));});
  await page.locator('#composer').evaluate(form=>form.requestSubmit());
  await filtered.getByRole('button',{name:'Go to message'}).press('Enter');
  await page.locator('#composer').waitFor(); assert.equal(await selector.getAttribute('aria-label'),'Filter by type: all');
  assert.equal(await page.locator('#text').inputValue(),'/stop');
  assert.deepEqual(await page.locator('#attachment-queue .file-name').allTextContents(),['local-only.txt']);
  assert.deepEqual(writes,[]); assert.equal((await claim()).job,null);
  await page.locator('#attachment-queue .remove-file').click(); await page.locator('#text').fill('');

  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth <= innerWidth));
  const next = await choice('Updated choice').elementHandle();
  const receipt = page.waitForResponse(r=>r.request().method()==='POST' && new URL(r.url()).pathname===root+'/interactions');
  await choice('Updated choice').tap(); assert.ok((await receipt).ok()); await next.evaluate(b=>b.click());
  const clicked = await claim(); assert.equal(clicked.job.kind,'action'); assert.equal(clicked.job.text,'Private follow-up: Updated choice');
  assert.ok(!clicked.job.attachments?.length); assert.equal(sent[0].file_ids,undefined);
  assert.equal(sent.length,1); assert.match(sent[0].callback_data,/^[a-f0-9]{32}$/); assert.equal(sent[0].text,undefined);
  await result(clicked,'Choice received.'); await file.locator('.reply-keyboard').waitFor({state:'detached'});
  // A new authorized menu can be issued after consumption. Recalling its
  // prompt invalidates it on the edit feed, without recalling the artifact.
  const {messages} = ok(await call(origin,device,root+'/messages'),200);
  const version = messages.find(m=>m.id===message_id).edit_sequence;
  ok(await post('menu',{generation:leased.generation,message_id,expected_edit_sequence:version,inline_keyboard:keys('After consumption')}),200);
  const last = await choice('After consumption').elementHandle();
  ok(await call(origin,device,root+'/messages/'+messages.find(m=>m.text==='Two small fixture files, please.').id,'DELETE'),200);
  assert.equal((await claim()).job,null); await file.locator('.reply-keyboard').waitFor({state:'detached'}); await last.evaluate(b=>b.click());
  assert.ok(await file.isVisible());
  // Recalling this file dissolves the batch but cannot move controls to the survivor.
  ok(await call(origin,device,root+'/messages/'+message_id,'DELETE'),200); await file.waitFor({state:'detached'});
  await page.locator('#messages .file-title').filter({hasText:'sibling.txt'}).waitFor();
  await next.evaluate(b=>b.click()); assert.equal(sent.length,1); assert.equal((await claim()).job,null); assert.deepEqual(errors,[]);
});
