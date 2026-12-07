const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {dateSequence} = require('./markdown-fixtures.cjs');

const context = vm.createContext({marked:require('./assets/marked-v18.4.0.umd.js'), TextEncoder,
  HTMLElement:class {}, customElements:{define(){}}});
vm.runInContext(readFileSync(path.join(__dirname, 'assets/agent-rich.js'), 'utf8'), context);
const parse = raw => context.messageMarkdownTokens(raw);
function flatten(tokens) {
  const all = [];
  function visit(items) {
    for (const token of Array.isArray(items) ? items : []) {
      all.push(token); visit(token.tokens); visit(token.items); visit(token.header);
      for (const row of token.rows || []) visit(row);
    }
  }
  visit(tokens); return all;
}

test('date-separated source keeps non-1 paragraph lines and visible soft breaks without rewriting', () => {
  const source = dateSequence(), tokens = parse(source), all = flatten(tokens);
  assert.equal(all.filter(t => t.type === 'list').length, 1);
  assert.equal(all.find(t => t.type === 'list').start, 1);
  assert.equal(all.filter(t => t.type === 'list_item').length, 3);
  for (const n of [4,7,9,12]) {
    const paragraph = tokens.find(t => t.type === 'paragraph' && t.text.includes('\n' + n + '. '));
    assert.ok(paragraph, 'non-1 date group remains a CommonMark paragraph');
    assert.ok(paragraph.tokens.some(t => t.type === 'br'), 'soft line break is visible');
  }
  assert.equal(all.filter(t => t.type === 'strong').length, 19);
  assert.equal(all.filter(t => t.type === 'em').length, 1);
});

test('separating blank lines creates actual lists with the requested start numbers', () => {
  const all = flatten(parse(dateSequence(true)));
  assert.equal(all.filter(t => t.type === 'list').map(t => t.start).join(','), '1,4,7,9,12');
  assert.equal(all.filter(t => t.type === 'list_item').length, 14);
});

test('CommonMark and GFM lexer handles nested blocks, tasks, tables, references and strike together', () => {
  const source = ['Title', '=====', '', '> - outer', '>   - **inner**', '', '- [x] done', '- [ ] later', '',
    '| Name | State |', '| :--- | ---: |', '| _Alpha_ | ~~old~~ |', '', '[Guide][ref]', '',
    '[ref]: https://example.org/guide?q=1#part', '', '---'].join('\n');
  const all = flatten(parse(source));
  for (const type of ['heading','blockquote','list','strong','em','checkbox','table','del','link','hr']) {
    assert.ok(all.some(t => t.type === type), type);
  }
  assert.equal(all.find(t => t.type === 'link').href, 'https://example.org/guide?q=1#part');
});

test('UTF-8 and token bounds preserve whole-source fallback; ordinary long messages still parse', () => {
  assert.ok(parse('😀'.repeat(16384)), 'exactly 64 KiB of UTF-8');
  assert.equal(parse('😀'.repeat(16385)), null, 'UTF-8 exceeds the byte limit before JS length does');
  assert.ok(parse(Array(1200).fill('line').join('\n')), 'the old 512-line cutoff is gone');
  assert.equal(parse('*a* '.repeat(8000)), null, 'large presentation has a finite node budget');
  assert.equal(parse('x'.repeat(65537)), null);
});

test('nested parser work has a finite depth and malformed syntax stays representable', () => {
  assert.equal(parse('> '.repeat(1000) + 'deep'), null);
  assert.ok(parse('> - outer\n>   - child\n>     - grandchild'));
  assert.ok(parse('**unfinished [label](broken\n' + String.fromCharCode(96).repeat(3) + '\nliteral'));
});
