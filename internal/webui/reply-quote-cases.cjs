const {test} = require('node:test');
const assert = require('node:assert/strict');
module.exports = ({fixture, post, root, message, turn}) => {
  const id = 'c'.repeat(32), text = '/stop\r\nOperator reply:\n🚢';
  async function open(opts) {
    const f = fixture(opts); f.state.commands.push({command:'stop',description:'Stop'}); await f.open();
    const row = f.row(message({id, text}));
    // This fixture stubs layout/menu dispatch. The packaged browser case uses
    // the actual article, native keyboard menu, dismissal and click path.
    row.closest = () => null; f.get('conversation').append(f.get('messages'));
    const action = () => f.run('interactions.quoteAction(rendered.get(testMessage.id))');
    const choose = async (b = action()) => { assert.ok(b); await b.fire('click', {composedPath:() => [b,row]}); };
    return Object.assign(f, {action, choose, row});
  }
  test('reply quote: no reads/writes on selection, blocks alternate sends, bounds Unicode and the combined prompt', async () => {
    const f = await open(); const requestCount = f.requests.length;
    const source = text + '🚢'.repeat(2000) + 'SECRET TAIL';
    f.run(`receiveEdit({...testMessage,text:${JSON.stringify(source)},edit_sequence:2})`);
    await f.type('/stop'); await f.choose();
    assert.equal(f.get('text').value,'/stop'); assert.equal(f.get('reply-excerpt').textContent,Array.from(source).slice(0,2000).join(''));
    assert.match(f.get('reply-source').textContent,/first 2,000 characters/); assert.equal(f.get('interaction-menu').hidden,true);
    assert.ok(f.get('attach').disabled); assert.ok(f.get('voice-record').disabled); assert.ok(f.get('interaction-commands').disabled);
    await f.type('é'.repeat(32768)); await f.send(); assert.match(f.get('interaction-feedback').textContent,/64 KiB/);
    await f.type('/stop'); assert.equal(f.get('send').title,'Send as text'); assert.equal(f.requests.length,requestCount);
    await f.send(); assert.equal(post(f).length,1);
    const [{p,body}] = post(f); assert.equal(p,root+'/interactions'); assert.equal(body.kind,'prompt');
    assert.match(body.text,/^Operator reply:\n\/stop\n\nQuoted shared message #1 \(c{32}\).*\n> \/stop\r\n> Operator reply:\n> 🚢/u);
    assert.ok(!body.text.includes('SECRET TAIL')); assert.deepEqual(Object.keys(body).sort(),['id','kind','revision','text']);
    assert.ok(f.get('reply-quote').hidden); assert.equal(f.get('text').value,'');
  });
  test('reply quote: scope or source changes never send a replacement or downgrade to a bare command', async () => {
    for (const fault of ['edit','hidden','view','revision','authority','signal','row removed']) {
      const f = await open(); await f.choose(); await f.type('/stop');
      if (fault==='edit') f.run(`receiveEdit({...testMessage,edit_sequence:1,text:'new unreviewed instructions'})`);
      if (fault==='hidden') { f.document.hidden=true; await f.document.fire('visibilitychange'); f.document.hidden=false; await f.document.fire('visibilitychange'); await turn(); }
      if (fault==='view') f.run(`selectView('devices'); selectView('timeline')`);
      if (fault==='revision') { f.state.revision='changed'; await f.status(); }
      if (fault==='authority') { f.state.can_operate=false; await f.status(); f.state.can_operate=true; await f.status(); }
      if (fault==='signal') f.run('authController.abort(); authController = new AbortController()');
      if (fault==='row removed') f.row.remove(); // No sync before requestSubmit: check again at admission.
      await f.send(); assert.deepEqual(post(f),[],fault); assert.ok(f.get('send').disabled); assert.equal(f.get('text').value,'/stop');
      assert.equal(f.get('reply-excerpt').textContent,''); assert.match(f.get('reply-note').textContent,/again or remove/);
      await f.get('reply-remove').fire('click'); assert.equal(f.get('text').value,'/stop'); assert.ok(f.get('reply-quote').hidden);
    }
  });
  test('reply quote: empty reply cannot send; quote-only work needs leave consent; lock wipes it and stale actions', async () => {
    const f = await open(); const old = f.action(); await f.choose(); await f.send(); assert.deepEqual(post(f),[]);
    f.get('timeline-select').value='default'; await f.get('timeline-select').fire('change');
    assert.match(f.prompts.at(-1).message,/discard unsent/i); assert.deepEqual(f.navigation,[]); assert.ok(!f.get('reply-quote').hidden);
    f.run('showAccess()'); await f.open(); await f.choose(old); assert.ok(f.get('reply-quote').hidden); assert.deepEqual(post(f),[]);
    assert.equal((await open({room:'default'})).action(),null);
  });
  test('reply quote: an old menu cannot choose an edited row; inline actions and file turns cannot bypass an empty reply', async () => {
    const f = await open(), stale = f.action();
    f.run(`receiveEdit({...testMessage,text:'reviewed second version',edit_sequence:1})`);
    await f.choose(stale); assert.equal(f.run('interactions.quoteDraft'),null);
    await f.choose(); assert.equal(f.get('reply-excerpt').textContent,'reviewed second version');
    const inline = f.row.querySelectorAll('button').find(b=>b.textContent==='Details');
    await inline.fire('click'); assert.deepEqual(post(f),[]);
    f.state.media_version=1; await f.status();
    f.get('attachment-queue').append(f.document.createElement('li')); f.run('updateComposer()'); await f.send();
    assert.ok(f.get('send').disabled); assert.equal(f.action(),null); assert.deepEqual(post(f),[]);
    assert.equal(f.run(`interactions.quoteAction({message:{...testMessage,kind:'file'}})`),null);
  });
  test('reply quote: unresolved admission locks the quote; checking the receipt never replays or clears a later text draft', async () => {
    const f = await open(); await f.choose(); await f.type('send once');
    f.handle = r => { if(r.method==='POST') throw Error('lost ACK'); }; await f.send(); await f.send();
    assert.equal(post(f).length,1); assert.ok(f.get('reply-remove').disabled); assert.equal(f.action(),null);
    await f.type('my next draft'); const id = post(f)[0].body.id;
    f.handle = r => r.p === root+'/interactions/'+id ? Response.json({id,state:'completed'}) : null;
    await f.get('interaction-check').fire('click'); await turn(); assert.ok(f.get('reply-quote').hidden);
    assert.equal(f.get('text').value,'my next draft'); assert.equal(post(f).length,1);
  });
};
