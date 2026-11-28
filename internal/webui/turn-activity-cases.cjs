// Exercise the shipped composer + device receipt reader. Only the clock and
// transport are controlled. A late reply can resolve even after cancellation.
const {test} = require('node:test');
const assert = require('node:assert/strict');

module.exports = ({fixture, post, root, message, deferred, turn}) => {
  const path = id => `${root}/interactions/${id}`;
  async function open() {
    const timers = new Set();
    const f = fixture({timers:{setTimeout(fn) { timers.add(fn); return fn; }, clearTimeout(fn) { timers.delete(fn); }}});
    await f.open();
    const expand = async () => { if (f.get('turn-panel').hidden) await f.get('turn-toggle').fire('click'); };
    return Object.assign(f, {
      tick: async () => { for (const fn of [...timers]) { timers.delete(fn); fn(); } await turn(); },
      submit: async text => { await f.type(text); await f.send(); return post(f).at(-1).body.id; },
      check: async () => { await expand(); await f.get('turn-check').fire('click'); },
      pick: async n => { await expand(); f.get('turn-picker').value = String(n); await f.get('turn-picker').fire('change'); },
      label: () => f.get('turn-status').textContent,
      calls: () => f.requests.map(r => [r.method, r.p]),
    });
  }

  test('turn activity: two jobs, out-of-order receipt, no foreign discovery or repeat POST', async () => {
    const f = await open(), foreign = '9'.repeat(32);
    f.row(message({id:foreign})); const before = f.calls();
    await f.pick(foreign); await f.check(); await f.tick();
    assert.deepEqual(f.calls(), before); assert.equal(f.label(), 'No receipts yet.'); assert.equal(f.get('turn-check').hidden, true);

    const a = await f.submit('First prompt'), held = deferred();
    f.handle = r => r.p === path(a) ? held.promise : null;
    assert.equal(f.label(), 'Queued'); await f.tick();
    const b = await f.submit('Second prompt'); assert.notEqual(a, b);
    const sent = f.calls(); assert.deepEqual(sent.slice(before.length), [
      ['POST', root+'/interactions'], ['GET', path(a)], ['POST', root+'/interactions'],
    ]);
    assert.equal(f.get('turn-picker').value, '2'); assert.equal(f.get('turn-picker').hidden, false);
    await f.type('A new draft'); f.handle = r => Response.json({id:b, state:'claimed', text:'not activity'});
    await f.check(); assert.equal(f.label(), 'Working');
    held.resolve(new Response(null, {status:401})); await turn(); // Old job cannot even disconnect this session.
    assert.equal(f.label(), 'Working'); assert.equal(f.get('turn-status').title, `Receipt: ${b}`);
    await f.pick(1); assert.equal(f.get('turn-check').textContent, 'Check this receipt');
    f.handle = () => Response.json({id:a, state:'failed'}); await f.check(); assert.equal(f.label(), 'Failed');
    await f.pick(2); f.handle = () => Response.json({id:b, state:'completed'}); await f.tick();
    assert.equal(f.label(), 'Completed'); assert.equal(f.get('turn-check').textContent, 'Check last receipt');
    assert.equal(f.get('turn-warning').textContent, 'Turn 1: Failed'); assert.equal(f.get('turn-dismiss').hidden, false);
    // Dismiss hides the warning for good; the receipt itself stays under Activity.
    await f.get('turn-dismiss').fire('click');
    assert.equal(f.get('turn-warning').textContent, ''); assert.equal(f.get('turn-dismiss').hidden, true);
    await f.pick(1); assert.equal(f.label(), 'Failed'); assert.equal(f.get('turn-warning').textContent, ''); await f.pick(2);
    await f.tick(); await f.check(); // Still available even with no result ACK in the browser.
    assert.deepEqual(f.calls().slice(sent.length), [['GET',path(b)],['GET',path(a)],['GET',path(b)],['GET',path(b)]]);
    assert.equal(f.get('text').value, 'A new draft'); assert.equal(f.run('interactions.unresolved'), null);
    assert.deepEqual([...f.storage.keys()], ['ferry_device_token']);
  });

  test('turn activity: uncertain submission keeps original receipt custody; a read failure is not a failed or repeat turn', async () => {
    const f = await open(); await f.submit('First admitted');
    f.handle = () => { throw Error('lost ACK'); };
    const id = await f.submit('Lost submission ACK'); assert.equal(f.run('interactions.unresolved'), id);
    assert.equal(f.get('interaction-check').hidden, false); assert.equal(f.get('turn-activity').hidden, true);
    const sent = f.calls(); await f.tick(); await f.check();
    assert.deepEqual(f.calls(), sent); // Do not silently reconcile (or check the previous turn instead).
    await f.type('Unrelated draft'); f.handle = () => Response.json({id, state:'queued'});
    await f.get('interaction-check').fire('click'); await turn();
    assert.equal(f.run('interactions.unresolved'), null); assert.equal(f.get('turn-activity').hidden, false);
    assert.equal(f.get('turn-panel').hidden, true); assert.equal(f.get('turn-warning').textContent, '');
    f.handle = () => { throw Error('network down'); }; await f.tick();
    assert.equal(f.get('turn-warning').textContent, 'Turn 2: Receipt unavailable'); await f.tick();
    for (const response of [new Response(null,{status:404}), Response.json({id, state:'private text'}),
      Response.json({id:'wrong', state:'completed'})]) {
      f.handle = () => response; await f.check(); await f.tick(); assert.equal(f.label(), 'Receipt unavailable · last reported: Queued');
    }
    await f.get('turn-dismiss').fire('click'); assert.equal(f.get('turn-warning').textContent, '');
    f.handle = () => Response.json({id, state:'unknown'}); await f.check(); await f.tick();
    assert.match(f.label(), /Outcome unknown · do not resend/);
    assert.match(f.get('turn-warning').textContent, /Outcome unknown/, 'a new problem on a dismissed turn warns again'); assert.equal(f.get('text').value, 'Unrelated draft');
    assert.equal(f.get('send').disabled, false); assert.equal(f.run('interactions.attachmentsLocked'), false);
    assert.deepEqual(f.calls().slice(sent.length), Array.from({length:6}, () => ['GET', path(id)]));
  });

  test('turn activity: hidden/other view cancels the read; only the same authorized room visit can repaint', async () => {
    for (const boundary of ['hidden','view','modal','room lost','lock','disconnect','token replaced','grant']) {
      const f = await open(), id = await f.submit('Admit this turn'), held = deferred();
      let signal;
      f.handle = (r, options) => { if (r.p === path(id)) { signal = options.signal; return held.promise; } };
      await f.tick(); assert.equal(signal.aborted,false);
      if (boundary === 'hidden') { f.document.hidden = true; await f.document.fire('visibilitychange'); }
      const query = f.document.querySelector;
      if (boundary === 'modal') {
        f.document.querySelector = s => s === 'dialog[open]' ? {} : query(s);
        await f.document.fire('focusin');
      }
      if (boundary === 'view') f.run("selectView('devices')");
      if (boundary === 'room lost') f.run('timelines.contentMissing()');
      if (boundary === 'lock') f.run('localGate.open=false; showAccess()');
      if (boundary === 'disconnect') f.run('showAccess()');
      if (boundary === 'token replaced') {
        f.storage.set('ferry_device_token','replaced'); await f.run("window.fire('storage',{key:'ferry_device_token'})");
      }
      if (boundary === 'grant') { f.state.can_operate = false; await f.status(); }
      assert.equal(signal.aborted, true, boundary); assert.equal(f.get('turn-activity').hidden, true);
      const stopped = f.calls(); await f.check(); await f.tick(); assert.deepEqual(f.calls(), stopped);
      if (boundary === 'hidden') { f.document.hidden = false; await f.document.fire('visibilitychange'); await turn(); }
      if (boundary === 'view') f.run("selectView('timeline')");
      if (boundary === 'modal') { f.document.querySelector = query; await f.document.fire('focusin'); }
      held.resolve(Response.json({id, state:'completed'})); await turn();
      if (['view','hidden','modal'].includes(boundary)) {
        assert.equal(f.label(),'Queued'); f.handle = () => Response.json({id, state:'cancelled'});
        await f.tick(); assert.equal(f.label(),'Cancelled'); assert.match(f.get('turn-warning').textContent,/Cancelled/);
      } else {
        assert.equal(f.get('turn-activity').hidden, true); assert.equal(f.get('turn-status').title,'');
      }
      assert.equal(post(f).length,1, boundary);
    }
  });

  test('turn activity: bounded retention and auto-check budget; manual GET still works while connector offline', async () => {
    const f = await open(), ids = [];
    for (let i=0; i<5; i++) ids.push(await f.submit(`Prompt ${i}`));
    assert.deepEqual(f.get('turn-picker').children.map(o => o.value), ['5','4','3','2']);
    const last = ids.at(-1); f.handle = r => r.p === path(last) ? Response.json({id:last, state:'claimed'}) : null;
    const sent = f.calls(); for (let i=0; i<20; i++) await f.tick();
    assert.deepEqual(f.calls().slice(sent.length), Array.from({length:12}, () => ['GET', path(last)]));
    assert.match(f.label(), /Working · auto-check paused/);
    f.state.online = false; await f.status(); await f.type('Unsuitable for sending while offline');
    assert.equal(f.get('send').disabled, true); const paused = f.calls();
    f.handle = () => Response.json({id:last, state:'completed'}); await f.check(); await f.tick();
    assert.equal(f.label(),'Completed'); assert.deepEqual(f.calls().slice(paused.length), [['GET',path(last)]]);
    assert.equal(f.get('text').value,'Unsuitable for sending while offline');
    const peer = await open(); peer.row(message({id:last})); const peerCalls = peer.calls();
    await peer.pick(last); await peer.check(); await peer.tick(); assert.deepEqual(peer.calls(),peerCalls);
  });
};
