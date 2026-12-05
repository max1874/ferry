// Exercise the shipped Markdown lexer/DOM renderer and Ferry's URL controls.
// All remote traffic is denied, so a mistaken image or preview fetch fails.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const {dateSequence} = require('./markdown-fixtures.cjs');
const tick = String.fromCharCode(96);

async function fixture(t, previews = false) {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM}); t.after(() => browser.close());
  const page = await browser.newPage(), unexpected = [];
  await page.route('**/*', route => { unexpected.push(route.request().url()); return route.abort(); });
  page.on('pageerror', e => unexpected.push(e.message)); t.after(() => assert.deepEqual(unexpected, []));
  await page.setContent('<main><article tabindex="0"><div class="message-body"><ferry-message-text class="message-text"></ferry-message-text></div></article></main><textarea id="raw"></textarea><button>Paint</button>');
  await page.addStyleTag({path:path.join(__dirname, 'assets/agent-rich.css')});
  const files = ['marked-v18.4.0.umd.js','link-preview.js','agent-rich.js'];
  if (previews) files.push('preview-bytes.js','site-preview.js');
  for (const file of files) await page.addScriptTag({path:path.join(__dirname, 'assets', file)});
  await page.addScriptTag({content:'(' + (() => {
    document.querySelector('button').onclick = () => {
      const body = document.querySelector('.message-body'), text = JSON.parse(document.querySelector('#raw').value);
      renderMessageLinks(body, {text}, {cards:false, videos:false});
    };
  }).toString() + ')();'});
  const render = async raw => {
    await page.locator('#raw').fill(JSON.stringify(raw)); await page.locator('button').click();
  };
  return {page, render, el:page.locator('.message-text'), body:page.locator('.message-body')};
}

test('date groups keep all fourteen readable items with or without a blank line after each date', async t => {
  const {render, el} = await fixture(t);
  await render(dateSequence());
  assert.equal(await el.locator('ol').count(), 1);
  assert.equal(await el.locator('ol').getAttribute('start'), '1');
  assert.equal(await el.locator('ol > li').count(), 3);
  assert.equal(await el.locator('strong').count(), 19);
  assert.equal(await el.locator('em').textContent(), 'first installment');
  for (const n of [4,7,9,12]) {
    const paragraph = el.locator('p').filter({hasText:n + '. Item ' + n});
    assert.equal(await paragraph.count(), 1);
    assert.match(await paragraph.innerText(), new RegExp('\n' + n + '\\. Item ' + n));
    assert.ok(await paragraph.locator('br').count() >= 2);
  }
  await render(dateSequence(true));
  assert.deepEqual(await el.locator('ol').evaluateAll(nodes => nodes.map(n => n.start)), [1,4,7,9,12]);
  assert.equal(await el.locator('ol > li').count(), 14);
});

test('nested blocks, task lists, tables, strike, code, escapes and reference links use one GFM display', async t => {
  const {render, el} = await fixture(t), url = 'https://example.org/guide?q=1#part';
  const source = ['# One', '', 'Setext', '------', '', '> quoted **strong**', '>', '> - outer', '>   - *inner*', '',
    '3. third', '4. fourth', '', '- [x] done', '- [ ] later', '',
    '| Name | Value |', '| :--- | ---: |', '| ~~old~~ | ' + tick + 'a\\|b' + tick + ' |', '',
    '[Guide][doc]', '', '[doc]: ' + url, '', 'A \\*literal\\* marker.', '',
    tick.repeat(3) + 'html', '<img src="https://outside.invalid/never"> **literal**', tick.repeat(3), '', '---'].join('\n');
  await render(source);
  assert.equal(await el.locator('h1').textContent(), 'One');
  assert.equal(await el.locator('h2').textContent(), 'Setext');
  assert.equal(await el.locator('blockquote ul ul em').textContent(), 'inner');
  assert.equal(await el.locator('ol').getAttribute('start'), '3');
  assert.deepEqual(await el.locator('ol > li').allTextContents(), ['third','fourth']);
  assert.equal(await el.locator('input[type=checkbox]:disabled').count(), 2);
  assert.equal(await el.locator('input:checked').count(), 1);
  assert.equal(await el.locator('td del').textContent(), 'old');
  assert.equal(await el.locator('td code').textContent(), 'a|b');
  assert.deepEqual(await el.locator('th').evaluateAll(nodes => nodes.map(n => n.style.textAlign)), ['left','right']);
  assert.equal(await el.getByRole('link', {name:'Guide'}).getAttribute('href'), url);
  assert.match(await el.textContent(), /A \*literal\* marker\./);
  assert.equal(await el.locator('pre code').textContent(), '<img src="https://outside.invalid/never"> **literal**');
  assert.equal(await el.locator('hr').count(), 1);
  assert.equal(await el.locator('img, iframe, script, video, audio').count(), 0);
  await render('7. [x] Ordered done\n8. [ ] Ordered pending');
  assert.equal(await el.locator('ol').getAttribute('start'), '7');
  assert.deepEqual(await el.locator('li').evaluateAll(nodes => nodes.map(node => getComputedStyle(node).listStyleType)),
    ['decimal','decimal'], 'ordered tasks retain their numbers before the checkbox');
  assert.ok(await el.locator('input').evaluateAll(nodes => nodes.every(node => parseFloat(getComputedStyle(node).marginInlineStart) >= 0)));
});

test('raw HTML stays literal, unsafe destinations stay inactive and Markdown images never fetch', async t => {
  const {page, render, el} = await fixture(t);
  const html = '<img src="https://outside.invalid/never" onerror="window.executed=true">\n<script>window.executed=true</script>';
  const source = [html, '', '![portrait *label*](https://images.example.org/photo.svg)', '',
    '[safe](https://example.org/?a=1#part) [script](jav&#x61;script:alert(1)) [data](data:text/html,evil)',
    '[file](file:///tmp/file) [protocol relative](//outside.invalid/) [userinfo](https://person@outside.invalid/)',
    '<https://example.org/autolink>', '', tick + 'https://code.example.org/inert' + tick].join('\n');
  await render(source);
  assert.equal(await el.locator('.markdown-literal-html').textContent(), html);
  assert.equal(await el.locator('.markdown-image').textContent(), 'Image: portrait label');
  assert.equal(await el.locator('.markdown-image a').getAttribute('href'), 'https://images.example.org/photo.svg');
  assert.deepEqual(await el.locator('a').evaluateAll(nodes => nodes.map(n => n.getAttribute('href'))),
    ['https://images.example.org/photo.svg','https://example.org/?a=1#part','https://example.org/autolink']);
  assert.ok(await el.locator('a').evaluateAll(nodes => nodes.every(n => n.target === '_blank' && n.rel === 'noopener noreferrer')));
  assert.equal(await el.locator('[src], [onerror], [onclick], script, iframe, form, style').count(), 0);
  assert.equal(await el.locator('code a').count(), 0);
  assert.equal(await page.evaluate(() => window.executed), undefined);
});

test('entities decode once after escapes, never as markup, and links validate the decoded destination', async t => {
  const {render, el} = await fixture(t);
  const source = ['&copy; &NotEqualTilde; &#x1f600; &notit; &copycat; &fjlig;', '', '\\&amp; / &#x26;amp; / &amp;amp;', '',
    '&lt;img src=x onerror=alert(1)&gt;', '', '[query](https://example.org/?a=1&amp;b=2)',
    '[blocked](java&#115;cript:alert(1))', '', tick + '&amp;' + tick].join('\n');
  await render(source);
  assert.match(await el.textContent(), /© ≂̸ 😀 &notit; &copycat; fj/);
  assert.match(await el.textContent(), /&amp; \/ &amp; \/ &amp;/);
  assert.match(await el.textContent(), /<img src=x onerror=alert\(1\)>/);
  assert.equal(await el.locator('img, [onerror]').count(), 0);
  assert.equal(await el.locator('a').count(), 1);
  assert.equal(await el.locator('a').getAttribute('href'), 'https://example.org/?a=1&b=2');
  assert.equal(await el.locator('code').textContent(), '&amp;');
});

test('overflow keeps the complete literal source without active links or preview traffic', async t => {
  const {render, el} = await fixture(t), url = 'https://example.org/guide';
  await render(Array(600).fill('**line**').join('\n'));
  assert.equal(await el.locator('strong').count(), 600);
  for (const source of [url + '\n' + '😀'.repeat(16384), '> '.repeat(1000) + url, url + '\n' + '*a* '.repeat(8000)]) {
    await render(source);
    assert.equal(await el.locator('.message-markdown').count(), 0);
    assert.equal(await el.textContent(), source);
    assert.equal(await el.locator('a').count(), 0);
  }
  await render('**Recovered**');
  assert.equal(await el.locator('strong').textContent(), 'Recovered');
});

test('cards intersect visible safe links with original source tokens and preserve dismissal identity', async t => {
  const {page, body} = await fixture(t, true);
  const prose = 'https://docs.example.org/guide', code = 'https://code.example.org/inert', cell = 'https://table.example.org/row';
  const source = ['See ' + prose + ' first.', '', tick + code + tick + ' stays code.', '',
    '| Site |', '| --- |', '| ' + cell + ' |', '', '[masked](https://label.example.org/no-card)', '',
    '<div>', 'https://html.example.org/inert', '</div>', '', '![photo](https://image.example.org/no-fetch.png)'].join('\n');
  await page.evaluate(raw => {
    window.editVersion = () => 0; window.asked = [];
    renderMessageLinks(document.querySelector('.message-body'), {id:'m', text:raw},
      {cards:true, videos:false}, async url => { asked.push(url); return Response.json({title:'Card for ' + url}); });
    FerryLinkPreview.setActiveView(document.querySelector('main'));
  }, source);
  for (const url of [prose, cell]) await body.locator('ferry-link-preview').getByRole('link', {name:'Card for ' + url, exact:true}).waitFor();
  assert.equal(await body.locator('.message-text code').textContent(), code);
  assert.equal(await body.locator('code a').count(), 0);
  assert.deepEqual(await page.evaluate(() => asked), [prose, cell]);
  assert.equal(await body.locator('ferry-link-preview').count(), 2);
  // A later edit keeps a removed card hidden while retaining its ordinary link.
  await page.evaluate(({raw, prose}) => {
    renderMessageLinks(document.querySelector('.message-body'), {id:'m', text:raw, dismissed_previews:[prose]},
      {cards:true, videos:false}, async url => { asked.push(url); return Response.json({title:'Card for ' + url}); });
  }, {raw:source, prose});
  assert.equal(await body.locator('ferry-link-preview').count(), 1);
  assert.equal(await body.locator('.message-text a').first().getAttribute('href'), prose);
  assert.deepEqual(await page.evaluate(() => asked), [prose, cell]);
});
