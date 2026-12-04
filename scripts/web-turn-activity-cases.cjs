// Packaged Web + a fixture connector. Only the connector sees the result
// response. The browser needs neither that ACK nor an ID from shared history.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');

module.exports = ({enable, sendTurn}) => {
  for (const [width,height,theme] of [[1280,840,'light'],[390,780,'light'],[320,568,'dark']]) {
    test(`admitted turn receipts: one quiet row, keyboard disclosure and visible exceptions at ${width}px`, async t => {
      const {page,root,claim,result,errors} = await enable(t);
      await page.setViewportSize({width,height}); await page.emulateMedia({colorScheme:theme});
      await page.waitForFunction(theme=>document.documentElement.dataset.theme===theme,theme);
      const toggle = page.getByRole('button',{name:'Activity',exact:true}), panel = page.locator('#turn-panel');
      const picker = page.getByRole('combobox',{name:'Receipt to follow'}), state = page.locator('#turn-status');
      const check = page.locator('#turn-check'), warning = page.locator('#turn-warning');
      async function snapshot(scenario,quiet = false) {
        await page.evaluate(()=>window.scrollTo({top:document.documentElement.scrollHeight,behavior:'instant'}));
        if (quiet) {
          assert.ok(await page.locator('#composer-timeline').isHidden());
          assert.equal(await page.locator('#interaction-bar').innerText(),'Commands\nActivity');
          const [a,b] = await page.evaluate(()=>['interaction-commands','turn-toggle'].map(id=>document.getElementById(id).getBoundingClientRect().toJSON()));
          assert.ok(Math.abs(a.y-b.y)<2 && a.right<=b.x && b.right<=width, 'one row at '+width);
        }
        if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,`agent-activity-${scenario}-${width}.png`)});
      }
      const row = text => page.locator('#messages article').filter({hasText:text});
      await toggle.waitFor(); await snapshot('empty',true);
      await toggle.focus(); await page.keyboard.press('Enter'); await state.filter({hasText:'No receipts yet.'}).waitFor();
      assert.ok(await check.isHidden()); await page.keyboard.press('Escape'); assert.ok(await panel.isHidden());
      const first = await sendTurn(page,root,'Review the shared notes.'); await row('Review the shared notes.').waitFor();
      await toggle.click(); await state.filter({hasText:'Queued'}).waitFor(); await check.press('Escape');
      assert.equal(await toggle.evaluate(b=>b===document.activeElement),true); await snapshot('queued',true);
      const last = await sendTurn(page,root,'List the follow-up items.'); await row('List the follow-up items.').waitFor();
      await snapshot('multiple',true);
      const writes = []; page.on('request',r=>{ if (r.method()==='POST') writes.push(new URL(r.url()).pathname); });
      async function read(name,{id},expected) {
        const ack = page.waitForResponse(r=>r.request().method()==='GET' && new URL(r.url()).pathname===`${root}/interactions/${id}`);
        await page.getByRole('button',{name,exact:true}).click(); assert.equal((await ack).status(),200);
        await state.filter({hasText:expected}).waitFor(); assert.equal(await state.textContent(),expected);
      }
      const lease = await claim(); assert.equal(lease.job.id,first.id);
      await page.locator('#text').fill('Do not replace this draft');
      await toggle.click(); await picker.selectOption('1'); await read('Check this receipt',first,'Working'); await snapshot('expanded');
      await result(lease,'Notes reviewed.'); await picker.selectOption('2'); await read('Check last receipt',last,'Queued');
      const next = await claim(); assert.equal(next.job.id,last.id); await result(next,'Follow-up items listed.');
      await read('Check last receipt',last,'Completed'); await row('Follow-up items listed.').waitFor();
      // A failed GET and an explicit unknown outcome are different problems, both visible while collapsed.
      const receipt = '**'+root+'/interactions/'+last.id;
      await page.route(receipt,route=>route.fulfill({status:503,body:''})); await check.click();
      await warning.filter({hasText:'Turn 2: Receipt unavailable'}).waitFor(); await check.press('Escape'); assert.ok(await panel.isHidden());
      await page.unroute(receipt); await page.route(receipt,route=>route.fulfill({json:{id:last.id,state:'unknown'}}));
      await toggle.click(); await check.click(); await warning.filter({hasText:'Outcome unknown · do not resend'}).waitFor();
      await check.press('Escape'); assert.ok(await panel.isHidden()); await snapshot('unknown');
      // The warning can be dismissed; it does not come back for the same problem.
      const dismiss = page.getByRole('button',{name:'Dismiss turn warning'}); await dismiss.click();
      await warning.filter({hasText:'Outcome unknown'}).waitFor({state:'detached'}).catch(()=>{});
      assert.equal(await warning.textContent(),''); assert.ok(await dismiss.isHidden());
      await toggle.click(); await check.click(); await page.locator('#turn-status').filter({hasText:'Outcome unknown'}).waitFor();
      assert.equal(await warning.textContent(),'','still dismissed after a fresh read'); await check.press('Escape');
      assert.equal(await page.locator('#text').inputValue(),'Do not replace this draft'); assert.ok(await page.locator('#send').isEnabled());
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
      assert.deepEqual(writes,[]); assert.deepEqual(errors,[]);
    });
  }
};
