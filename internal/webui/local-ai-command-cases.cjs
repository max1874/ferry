// Register with the real app/DOM/transport fixture in local-ai.unit.test.cjs.
const {test} = require('node:test');
const assert = require('node:assert/strict');

module.exports = function commandCases({fixture, post, root, message, deferred, turn}) {
  const expanded = 'start help sessions new disconnect status model thinking settings queue name compact continue next abort stop'.split(' ');
  const legacy = ['help', 'status', 'queue', 'abort', 'stop'];
  const catalogue = commands => commands.map(command => ({command, description:command}));
  function setup(opts, commands = expanded) {
    const f = fixture(opts);
    f.state.commands = catalogue(commands);
    return f;
  }
  async function submitDraft(f, text, kind) {
    const before = post(f).length;
    await f.type(text);
    assert.equal(post(f).length, before, 'typing must not POST');
    assert.equal(f.get('send').title, kind === 'prompt' ? 'Send as text' : 'Send', JSON.stringify(text));
    await f.send();
    assert.equal(post(f).length, before + 1);
    const request = post(f).at(-1);
    assert.deepEqual(request, {method:'POST', p:root+'/interactions', body:{id:request.body.id, revision:f.state.revision, kind, text}});
  }

  test('command catalogue: completion only prefills; explicit Send preserves supported arguments', async () => {
    const f = setup(undefined, [...expanded, 'pick', 'view']);
    await f.open(); await f.type('/');
    const menu = f.get('interaction-menu'), options = menu.querySelectorAll('button');
    assert.deepEqual(options.map(b => b.textContent), expanded.map(c => '/'+c));
    await options.find(b => b.textContent === '/sessions').fire('click');
    assert.equal(menu.hidden, true); assert.equal(f.get('text').value, '/sessions');
    assert.deepEqual(post(f), []);
    for (const text of [...expanded.map(c => '/'+c), '/sessions active', '/sessions archived', '/sessions page 2',
      '/sessions 3', '/sessions 736fa5e4-bd31', '/model local/Model:v2', '/thinking off', '/thinking high', '/thinking max',
      '/queue clear', '/name Réunion  週五', '/name '+'é'.repeat(40)]) await submitDraft(f, text, 'command');
  });

  test('command catalogue: unknown, reserved, malformed and multiline slash drafts stay visibly literal', async () => {
    const f = setup(undefined, [...expanded, 'pick', 'view']); await f.open();
    for (const text of ['/unknown', '/session 2', '/pick', '/pick '+'a'.repeat(32), '/view', '/view '+'b'.repeat(32), '/etc/hosts',
      '/help me', '/stop now', '/settings archive', '/queue clearly', '/sessions page 0', '/sessions page 2 extra',
      '/name ', '/name  draft', '/name café ', '/name '+'é'.repeat(41), '/model id/one more', '/thinking unsure',
      '/sessions\tarchived', '/sessions\narchived', '/model id\n', '/name first\r\nsecond', '/name x\u2028y', '/unknown\n/stop']) {
      await submitDraft(f, text, 'prompt');
    }
    await f.type('/pi'); assert.equal(f.get('interaction-menu').hidden, true);
    f.state.commands = catalogue(['pick','view']); await f.status(); await f.type('/');
    assert.equal(f.get('interaction-commands').hidden, true);
    assert.equal(f.get('interaction-menu').hidden, true);
  });

  test('command catalogue: a five-command refresh leaves the draft intact; Default never uses the interaction route', async () => {
    const f = setup(); await f.open(); await f.type('/queue clear');
    assert.equal(f.get('send').title, 'Send');
    f.state.commands = catalogue(legacy); await f.status(); // same binding revision, different worker
    assert.equal(f.get('text').value, '/queue clear'); assert.equal(f.get('send').title, 'Send as text');
    assert.deepEqual(post(f), []); await f.send(); assert.equal(post(f)[0].body.kind, 'prompt');
    await f.type('/'); assert.deepEqual(f.get('interaction-menu').querySelectorAll('button').map(b => b.textContent), legacy.map(c => '/'+c));
    await submitDraft(f, '/queue', 'command'); await submitDraft(f, '/sessions archived', 'prompt');

    const ordinary = setup({room:'default'}); await ordinary.open(); await ordinary.type('/queue clear');
    assert.equal(ordinary.get('interaction-menu').hidden, true); await ordinary.send();
    assert.deepEqual(post(ordinary), [{method:'POST', p:'/api/v1/messages/text', body:{text:'/queue clear'}}]);
  });

  test('command catalogue: a busy session does not consume the button or retry it automatically', async () => {
    const f = setup(); await f.open();
    const row = f.row(message()), choice = row.querySelectorAll('button').find(b => b.textContent === 'Details');
    f.handle = r => r.method === 'POST' ? Response.json({error:{code:'ai_session_busy', message:'session choice requires settled work; check the queue and retry'}}, {status:409}) : null;
    await choice.fire('click'); await turn(); assert.equal(post(f).length, 1);
    assert.match(f.get('interaction-feedback').textContent, /Not submitted: Session busy.+inspect \/queue/);
    await f.status(); assert.match(f.get('interaction-feedback').textContent, /Session busy/);
    await f.type('/queue'); assert.equal(f.get('interaction-feedback').textContent, '');
    assert.equal(f.get('interaction-menu').hidden, true); assert.equal(f.get('send').title, 'Send');
    await choice.fire('click'); assert.equal(post(f).length, 1);
    await f.type(''); assert.equal(f.get('interaction-feedback').textContent, '');
    f.handle = null; await choice.fire('click'); await turn(); assert.equal(post(f).length, 2);
    assert.equal(post(f)[1].body.callback_data, post(f)[0].body.callback_data);
    assert.notEqual(post(f)[1].body.id, post(f)[0].body.id);
    assert.equal(f.get('turn-status').textContent, 'Queued'); assert.equal(f.get('interaction-feedback').textContent, '');
  });

  test('command catalogue: a late busy rejection is not a rejection of the replacement draft; a lost ACK still blocks it', async () => {
    const f = setup(); await f.open(); const held = deferred();
    f.handle = r => r.method === 'POST' ? held.promise : null;
    await f.type('/new'); const sending = f.send(); await f.type('/queue');
    held.resolve(Response.json({error:{code:'ai_session_busy', message:'session choice requires settled work; check the queue and retry'}}, {status:409}));
    await sending; await turn(); await f.status();
    assert.equal(f.get('interaction-feedback').textContent, ''); assert.equal(f.get('text').value, '/queue');
    assert.deepEqual(post(f).map(r => r.body.text), ['/new']);
    f.handle = r => { if (r.method === 'POST') throw Error('Lost connection'); };
    await f.send(); await f.type('/help'); await f.send();
    assert.match(f.get('interaction-feedback').textContent, /Outcome unknown/); assert.equal(f.get('interaction-check').hidden, false);
    assert.deepEqual(post(f).map(r => [r.body.kind,r.body.text]), [['command','/new'],['command','/queue']]);
  });

  test('command catalogue: an actual rejected /queue keeps its draft and a specific server reason; no automatic resubmission', async () => {
    const f = setup(); await f.open(); await f.type('/queue');
    for (const [message,expected] of [
      ['session choice requires settled work; check the queue and retry','Session busy. Wait for current work to finish.'],
      ['A change is pending. Wait for it to finish.','A change is pending. Wait for it to finish.'],
    ]) {
      const before = post(f).length;
      f.handle = r => r.method === 'POST' ? Response.json({error:{code:'ai_session_busy',message}}, {status:409}) : null;
      await f.send(); await turn(); await f.status();
      assert.equal(post(f).length,before+1); assert.equal(post(f).at(-1).body.kind,'command');
      assert.equal(f.get('text').value,'/queue'); assert.equal(f.get('interaction-feedback').textContent,'Not submitted: '+expected);
    }
  });

  test('command catalogue: stale suggestions and late ACKs preserve edits; reply buttons still post opaque actions', async () => {
    const f = setup(); await f.open(); await f.type('/');
    const suggestion = f.get('interaction-menu').querySelectorAll('button').find(b => b.textContent === '/name');
    // A changed value can precede its input event. Even a still-matching prefix is a newer draft.
    f.get('text').value = '/na'; await suggestion.fire('click'); assert.equal(f.get('text').value, '/na');
    const row = f.row(message({reply_markup:{inline_keyboard:[[{text:'/queue clear', callback_data:'opaque-choice'}]]}}));
    const choice = row.querySelectorAll('button').find(b => b.textContent === '/queue clear');
    await f.type('/name Keep this'); await choice.fire('click'); assert.deepEqual(post(f), []);
    const held = deferred(); f.handle = r => r.method === 'POST' ? held.promise : null;
    const sending = f.send(), first = post(f)[0];
    await f.type('/name Newer draft'); held.resolve(Response.json({id:first.body.id, state:'queued'})); await sending;
    assert.equal(f.get('text').value, '/name Newer draft'); assert.equal(post(f).length, 1);
    f.handle = null; await f.type(''); await choice.fire('click'); await turn();
    const action = post(f)[1]; assert.equal(post(f).length, 2);
    assert.deepEqual(action, {method:'POST', p:root+'/interactions', body:{id:action.body.id, revision:f.state.revision, kind:'action', callback_data:'opaque-choice'}});
  });
};
