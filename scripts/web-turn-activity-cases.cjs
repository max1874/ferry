// Packaged Web + a fixture connector. Only the connector sees the result
// response. The browser needs neither that ACK nor an ID from shared history.
const {test} = require('node:test');
const assert = require('node:assert/strict');

module.exports = ({enable, sendTurn}) => {
  test('admitted turn receipts: follow two explicitly sent turns and check the last on phone Web', async t => {
    const {page, root, claim, result, errors} = await enable(t);
    const first = await sendTurn(page, root, 'First receipt fixture');
    const last = await sendTurn(page, root, 'Second receipt fixture');
    const writes = []; page.on('request', r => { if (r.method() === 'POST') writes.push(new URL(r.url()).pathname); });
    const picker = page.getByRole('combobox', {name:'Receipt to follow'}), state = page.locator('#turn-status');
    const check = async (name, {id}, expected) => {
      const ack = page.waitForResponse(r => r.request().method() === 'GET' && new URL(r.url()).pathname === `${root}/interactions/${id}`);
      await page.getByRole('button', {name, exact:true}).click(); assert.equal((await ack).status(),200);
      await state.filter({hasText:expected}).waitFor(); assert.equal(await state.textContent(), expected);
    };
    const lease = await claim(); assert.equal(lease.job.id, first.id);
    await page.locator('#text').fill('Do not replace this draft');
    await picker.selectOption('1'); await check('Check this receipt', first, 'Working');
    await result(lease, 'First turn finished');
    await page.setViewportSize({width:360, height:740});
    await picker.selectOption('2'); await check('Check last receipt', last, 'Queued');
    const next = await claim(); assert.equal(next.job.id,last.id); await result(next,'Second turn finished');
    await check('Check last receipt', last, 'Completed');
    assert.equal(await page.locator('#text').inputValue(),'Do not replace this draft');
    assert.ok(await page.locator('#send').isEnabled());
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    assert.deepEqual(writes,[]); assert.deepEqual(errors,[]);
  });
};
