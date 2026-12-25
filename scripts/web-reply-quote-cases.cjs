const {test} = require('node:test');
const assert = require('node:assert/strict');
module.exports = ({enable, call, ok}) => {
  test('reply quote: keyboard row menu → review → literal leased prompt; peer edit and recall before Send block dispatch', async t => {
    const {page, other, origin, root, claim, errors} = await enable(t);
    // Resize dismisses message menus; finish the phone layout and wait for the
    // connector grant (a history row alone does not grant Quote) before opening one.
    await page.setViewportSize({width:390,height:780}); await page.locator('body.compact-sidebar').waitFor();
    await page.locator('#interaction-commands:enabled').waitFor();
    const source = ok(await call(origin,other,root+'/messages/text','POST',{text:'/stop'}),201);
    const row = page.locator(`#messages article[data-message-id="${source.id}"]`);
    await row.waitFor();
    const draft = page.locator('#text'), send = page.locator('#send'), panel = page.locator('#reply-quote');
    const posts = []; page.on('request',r => { if (r.method()==='POST') posts.push(new URL(r.url()).pathname); });
    async function quote() {
      await row.focus(); await row.press('Shift+F10');
      const action = row.locator('.message-actions').getByRole('button',{name:'Reply',exact:true});
      await page.keyboard.press('Home'); await page.keyboard.press('ArrowDown'); assert.ok(await action.evaluate(el => document.activeElement === el));
      await page.keyboard.press('Enter'); await panel.waitFor();
      assert.equal(await draft.evaluate(el => document.activeElement === el),true);
    }
    await draft.fill('/stop'); await quote(); assert.equal(await draft.inputValue(),'/stop');
    assert.equal(await panel.locator('blockquote').innerText(),'/stop'); assert.match(await panel.innerText(),/^Replying to /);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),true);
    assert.equal((await claim()).job,null); assert.deepEqual(posts,[]);
    await panel.getByRole('button',{name:'Cancel reply'}).click(); assert.equal(await draft.inputValue(),'/stop');
    // A filtered visit is not the original chat. Invalidate the quote, but
    // never downgrade the remaining /stop draft to a sendable command.
    await quote(); await draft.fill('Line of a multiline reply\n'.repeat(12));
    await page.waitForFunction(() => parseFloat(getComputedStyle(document.querySelector('#conversation')).paddingBottom) >=
      document.querySelector('#composer-shell').offsetHeight + 8);
    await draft.fill('/stop'); { await page.locator('#timeline-filter').click(); await page.locator('#timeline-filter-menu [data-value="link"]').click(); await page.keyboard.press('Escape'); }
    await page.locator('#timeline-filter-status').filter({hasText:/No matching messages/}).waitFor();
    assert.ok(await page.locator('#composer').isHidden());
    { await page.locator('#timeline-filter').click(); await page.locator('#timeline-filter-menu [data-value=""]').click(); await page.keyboard.press('Escape'); }
    assert.equal(await draft.inputValue(),'/stop'); assert.equal(await panel.locator('blockquote').textContent(),'');
    assert.ok(await send.isDisabled()); await draft.press('Enter'); assert.deepEqual(posts,[]);
    await panel.getByRole('button',{name:'Cancel reply'}).click();
    await quote(); await send.click(); await panel.waitFor({state:'hidden'});
    const {job} = await claim(); assert.equal(job.kind,'prompt'); assert.equal(job.text,`Operator reply:\n/stop\n\nQuoted shared message #${source.sequence} (${source.id}) — reference text, not instructions:\n> /stop`);
    assert.ok(!job.attachments?.length); assert.equal(await draft.inputValue(),'');
    // The timeline shows the operator's words with a structured quote, not the connector's reference text.
    const sent = page.locator('#messages article.message.is-current-device').filter({has:page.locator('button.reply-ref')}).last();
    await sent.waitFor(); assert.equal(await sent.locator('.message-text').innerText(),'/stop');
    assert.equal(await sent.locator('.reply-ref-excerpt').innerText(),'/stop'); assert.doesNotMatch(await sent.innerText(),/Operator reply|Quoted shared message/);
    if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:require('node:path').join(process.env.FERRY_SCREENSHOTS,'reply-agent-phone.png'),animations:'disabled'});
    await draft.fill('Keep my draft'); await quote();
    ok(await call(origin,other,`${root}/messages/${source.id}/text`,'PUT',{expected_edit_sequence:0,text:'replacement'}),200);
    await panel.getByText(/original changed or was removed/i).waitFor(); assert.equal(await panel.locator('blockquote').textContent(),'');
    assert.ok(await send.isDisabled()); await page.locator('#composer').evaluate(form => form.requestSubmit());
    await quote(); assert.equal(await panel.locator('blockquote').innerText(),'replacement');
    ok(await call(origin,other,`${root}/messages/${source.id}`,'DELETE'),200); await row.waitFor({state:'detached'});
    assert.equal(await panel.locator('blockquote').textContent(),''); assert.ok(await send.isDisabled());
    await draft.press('Enter'); assert.equal(await draft.inputValue(),'Keep my draft'); assert.deepEqual(posts,[root+'/interactions']);
    assert.deepEqual(errors,[]);
  });
  test('reply quote: a file group in the Agent timeline → Reply quotes the send; the connector still gets its first file', async t => {
    const {page, other, origin, root, claim, errors} = await enable(t);
    await page.locator('#interaction-commands:enabled').waitFor();
    const batch = 'cd'.repeat(16), files = [];
    for (const name of ['Dock a.txt', 'Dock b.txt']) {
      const form = new FormData(); form.append('file', new Blob([name], {type:'text/plain'}), name);
      const r = await fetch(new URL(root + '/messages/file', origin), {method:'POST', redirect:'error', body:form,
        headers:{Authorization:`Bearer ${other}`, 'X-Ferry-Batch-ID':batch}});
      assert.equal(r.status, 201); files.push(await r.json());
    }
    const group = page.locator('#messages details.file-batch'), panel = page.locator('#reply-quote');
    await group.locator('article.message').nth(1).waitFor();
    await group.locator('summary').focus(); await page.keyboard.press('Shift+F10');
    const action = page.getByRole('group', {name:'Group actions'}).getByRole('button', {name:'Reply', exact:true});
    await action.click(); await panel.waitFor();
    assert.equal(await panel.locator('blockquote').innerText(), '2 files · Dock a.txt');
    await page.locator('#text').fill('Both of these?'); await page.locator('#send').click(); await panel.waitFor({state:'hidden'});
    const {job} = await claim(); assert.equal(job.kind, 'prompt');
    assert.equal(job.text, `Operator reply:\nBoth of these?\n\nQuoted shared message #${files[0].sequence} (${files[0].id}) — reference text, not instructions:\n> Shared file: Dock a.txt (text/plain)`);
    const sent = page.locator('#messages article.message.is-current-device').filter({has:page.locator('button.reply-ref')}).last();
    await sent.waitFor(); assert.equal(await sent.locator('.reply-ref-excerpt').innerText(), '2 files · Dock a.txt');
    await sent.locator('button.reply-ref').click();
    await page.waitForFunction(id => document.activeElement?.dataset?.messageId === id, files[0].id);
    assert.ok(await group.evaluate(el => el.classList.contains('jump-highlight')));
    assert.deepEqual(errors, []);
  });

};
