// Exercise the shipped renderer with real DOM nodes and Ferry's URL tokenizer.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

async function fixture(t) {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM}); t.after(() => browser.close());
  const page = await browser.newPage(), unexpected = [];
  await page.route('**/*', route => { unexpected.push(route.request().url()); return route.abort(); });
  page.on('pageerror', e => unexpected.push(e.message)); t.after(() => assert.deepEqual(unexpected, []));
  await page.setContent('<article><div class="message-body"><ferry-agent-text class="message-text"></ferry-agent-text></div></article><textarea id="raw"></textarea><button>Paint</button>');
  for (const file of ['link-preview.js','agent-rich.js']) await page.addScriptTag({path:path.join(__dirname, 'assets', file)});
  await page.addScriptTag({content:`document.querySelector('button').onclick = () => {
    const body = document.querySelector('.message-body'), text = JSON.parse(document.querySelector('#raw').value);
    renderMessageLinks(body, {text}, {links:'address'});
    body.firstElementChild.formatAnswer(text);
  };`});
  const render = async raw => {
    await page.locator('#raw').fill(JSON.stringify(raw)); await page.locator('button').click();
  };
  return {render, el:page.locator('.message-text')};
}

test('flat blocks, literal code, conservative delimiter pairs, file paths and URLs', async t => {
  const {render, el} = await fixture(t), url = 'https://example.org/(_part_)/a`b`/a_b?q=1#f';
  await render(['# One','###### Six','> quoted **strong**','> next','',
    '- `A * b`','+ **bold and _italic_**','3. three','4) four','',
    '*italics*. __strong__, my_file_name and src/_private_/__init__.py',
    '**Open __init__.py** (not _two_words_.py) and ``literal ` marker``.',
    `Address (${url}),`, '````js src/my_file.js', '```', '<a href="bad">**x**</a>', '', ` ${url} `, '````',
    '~~~cpp', 'unclosed at EOF: `code`'].join('\r\n'));
  assert.deepEqual(await el.locator('.agent-rich > *').evaluateAll(nodes => nodes.map(n => n.localName)),
    ['h1','h6','blockquote','ul','ol','p','pre','pre']);
  assert.equal(await el.locator('blockquote').textContent(), 'quoted strong\nnext');
  assert.equal(await el.locator('blockquote strong').textContent(), 'strong');
  assert.equal(await el.locator('ul > li > code').textContent(), 'A * b');
  assert.equal(await el.locator('li > strong > em').textContent(), 'italic');
  assert.equal(await el.locator('ol').getAttribute('start'), '3');
  assert.deepEqual(await el.locator('ol > li').allTextContents(), ['three','four']);
  assert.equal(await el.locator('p em').textContent(), 'italics');
  assert.deepEqual(await el.locator('p strong').allTextContents(), ['strong','Open __init__.py']);
  assert.match(await el.locator('p').textContent(), /my_file_name and src\/_private_\/__init__\.py/);
  assert.match(await el.locator('p').textContent(), /not _two_words_\.py/);
  assert.equal(await el.locator('p code').textContent(), 'literal ` marker');
  assert.equal(await el.locator('a').textContent(), url);
  assert.deepEqual(await el.locator('a').evaluate(a => [a.getAttribute('href'),a.target,a.rel]), [url,'_blank','noopener noreferrer']);
  assert.deepEqual(await el.locator('pre code').allTextContents(), [`\`\`\`\n<a href="bad">**x**</a>\n\n ${url} `, 'unclosed at EOF: `code`']);
});

test('raw HTML, images, masked links, unsafe addresses and unsupported syntax never become active content', async t => {
  const {render, el} = await fixture(t), safe = 'https://youtu.be/dQw4w9WgXcQ';
  const raw = ['<img src="https://outside.invalid/x" onerror="oops()"> <script>oops()</script>',
    '![avatar](https://outside.invalid/image.svg) [Ferry](javascript:run())',
    '[bank](https://outside.invalid/) ftp://outside.invalid/ data:text/html,bad //outside.invalid/',
    'https://user@outside.invalid/ https://outside.invalid/\u202Eabc','literal `oops, ***three***, my_var_1, **unfinished',
    `${safe} then \`example: ${safe} inside\``].join('\n');
  await render(raw);
  assert.equal(await el.locator('p').textContent(), raw.replace(/`example: (.*) inside`/, 'example: $1 inside'));
  assert.deepEqual(await el.locator('*').evaluateAll(nodes => [...new Set(nodes.map(n => n.localName))].sort()), ['a','code','div','p']);
  assert.equal(await el.locator('a').getAttribute('href'), safe);
  assert.equal(await el.locator('code a, [src], [onclick], [onerror], [style]').count(), 0);
});

test('bounded projection; on overflow retain the entire linkified source and original link limits', async t => {
  const {render, el} = await fixture(t), url = 'https://example.org/a_b';
  await render(Array(65).fill(`- ${url}`).join('\n'));
  assert.equal(await el.locator('a').count(), 64); assert.equal(await el.locator('li').count(), 65);
  assert.equal(await el.locator('li').last().textContent(), url);
  await render('**ok**'.padEnd(65536)); assert.equal(await el.locator('strong').textContent(), 'ok');
  for (const [raw, anchors] of [[`${url} **hi**`.padEnd(65537),0],
    [[url,...Array(512).fill('- hi')].join('\r\n'),1], [url + ' ' + '*a* '.repeat(257),1]]) {
    await render(raw);
    assert.equal(await el.locator('.agent-rich').count(), 0); assert.equal(await el.textContent(), raw);
    assert.equal(await el.locator('a').count(), anchors);
  }
  await render('- fine again'); assert.equal(await el.locator('li').textContent(), 'fine again');
});

test('pipe tables: header, alignment, inline formatting and links in cells; near-misses stay paragraphs', async t => {
  const {render, el} = await fixture(t), url = 'https://example.org/a_b';
  await render(['Encontrei 2 tarefas:', '',
    '| Tarefa | Agendamento (Brasília) | Status |', '|---|:---:|--:|',
    '| 🔍 **Outlook** — triagem | Todos os dias às 07h | ✅ ok |',
    `| \`a | b\` and a\\|b | ${url} |`, '| only one cell |', '',
    'Not a table | because', 'no delimiter follows', '',
    'a | b', '---', '', '| x | y |', '|---|---|---|'].join('\n'));
  assert.deepEqual(await el.locator('.agent-rich > *').evaluateAll(nodes => nodes.map(n => n.localName)), ['p','div','p','p','p']);
  const table = el.locator('.agent-table table');
  assert.deepEqual(await table.locator('th').allTextContents(), ['Tarefa','Agendamento (Brasília)','Status']);
  assert.deepEqual(await table.locator('th').evaluateAll(ths => ths.map(th => th.style.textAlign)), ['','center','right']);
  assert.deepEqual(await table.locator('tbody tr').evaluateAll(rows => rows.map(r => [...r.children].map(c => c.textContent))),
    [['🔍 Outlook — triagem','Todos os dias às 07h','✅ ok'], ['a | b and a\\|b', url, ''], ['only one cell','','']]);
  assert.equal(await table.locator('tbody strong').textContent(), 'Outlook');
  assert.equal(await table.locator('tbody code').textContent(), 'a | b');
  assert.equal(await table.locator('tbody a').getAttribute('href'), url);
  assert.match(await el.locator('.agent-rich > p').nth(1).textContent(), /Not a table \| because\nno delimiter follows/);
  // A delimiter row with a different cell count is not a table either.
  assert.deepEqual(await el.locator('.agent-rich > p').evaluateAll(ps => ps.slice(2).map(p => p.textContent)), ['a | b\n---', '| x | y |\n|---|---|---|']);
});

test('an answer link keeps its card through the rich projection; an address shown as code is not a link and asks for none', async t => {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM}); t.after(() => browser.close());
  const page = await browser.newPage(), unexpected = [];
  await page.route('**/*', route => { unexpected.push(route.request().url()); return route.abort(); });
  page.on('pageerror', e => unexpected.push(e.message)); t.after(() => assert.deepEqual(unexpected, []));
  await page.setContent('<main><article><div class="message-body"><ferry-agent-text class="message-text"></ferry-agent-text></div></article></main>');
  for (const file of ['preview-bytes.js','link-preview.js','site-preview.js','agent-rich.js']) await page.addScriptTag({path:path.join(__dirname, 'assets', file)});
  const prose = 'https://docs.example.org/guide', code = 'https://code.example.org/inert', cell = 'https://table.example.org/row';
  const raw = [`See ${prose} first.`, '', `\`${code}\` stays code.`, '', '| Site |', '| --- |', `| ${cell} |`].join('\n');
  await page.evaluate(raw => {
    window.editVersion = () => 0; window.asked = [];
    const body = document.querySelector('.message-body');
    // What app.js does for an Agent reply while the server-wide link preview setting is enabled.
    renderMessageLinks(body, {id:'m', text:raw}, {cards:true, videos:false}, async url => { asked.push(url); return Response.json({title:`Card for ${url}`}); });
    body.firstElementChild.formatAnswer(raw);
    FerryLinkPreview.setActiveView(document.querySelector('main'));
  }, raw);
  const body = page.locator('.message-body');
  for (const url of [prose, cell]) await body.locator('ferry-link-preview').getByText(`Card for ${url}`, {exact:true}).waitFor();
  assert.equal(await body.locator('p a').getAttribute('href'), prose); assert.equal(await body.locator('td a').getAttribute('href'), cell);
  assert.equal(await body.locator('code').textContent(), code); assert.equal(await body.locator('code a').count(), 0);
  // Give a mistaken third lookup the chance to start.
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  assert.deepEqual(await page.evaluate(() => asked), [prose, cell]);
  assert.equal(await body.locator('ferry-link-preview:not(:empty)').count(), 2);
});
