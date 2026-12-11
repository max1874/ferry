const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture} = require('./web-test-fixture.cjs');

test('theme is resolved before the application script loads, including saved overrides', async t => {
  const {page, errors} = await startFixture(t);
  for (const {os, saved, expected} of [
    {os:'dark', saved:null, expected:'dark'},
    {os:'light', saved:'dark', expected:'dark'},
    {os:'dark', saved:'light', expected:'light'},
    {os:'light', saved:null, expected:'light'},
  ]) {
    await page.emulateMedia({colorScheme:os});
    await page.evaluate(saved => {
      if (saved === null) localStorage.removeItem('ferry.web.v1.theme');
      else localStorage.setItem('ferry.web.v1.theme', JSON.stringify(saved));
    }, saved);
    let release, continued;
    const blocked = new Promise(resolve => { release = resolve; });
    const handled = new Promise(resolve => { continued = resolve; });
    await page.route('**/app.js', async route => { await blocked; await route.continue(); continued(); });
    await page.goto(page.url(), {waitUntil:'commit'});
    await page.waitForFunction(expected => document.documentElement.dataset.theme === expected, expected);
    await page.waitForFunction(expected => getComputedStyle(document.documentElement).backgroundColor === (expected === 'dark' ? 'rgb(32, 36, 43)' : 'rgb(244, 245, 247)'), expected);
    const actual = await page.evaluate(() => ({
      theme:document.documentElement.dataset.theme,
      scheme:document.querySelector('meta[name="color-scheme"]').content,
      chrome:document.querySelector('meta[name="theme-color"]').content,
    }));
    assert.deepEqual(actual, {theme:expected, scheme:expected, chrome:expected === 'dark' ? '#20242b' : '#f4f5f7'});
    release();
    await handled;
    await page.unroute('**/app.js');
    await page.waitForLoadState('load');
  }
  assert.deepEqual(errors, []);
});
