// Run headers retain shared identity across grouping, deletion and later profile reads.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture, sendText} = require('./web-test-fixture.cjs');
const {openView} = require('../internal/webui/test-actions.cjs');

async function api(p, path, method = 'GET', body) {
  return p.evaluate(async ({path, method, body}) => {
    const r = await fetch(path, {method, headers:{Authorization:'Bearer '+localStorage.getItem('ferry_device_token'),
      ...(body && {'Content-Type':'application/json'})}, ...(body && {body:JSON.stringify(body)})});
    if (!r.ok) throw new Error(method+' '+path+': '+r.status);
    return r.status === 204 ? null : r.json();
  }, {path, method, body});
}
const run = (p, text) => p.locator('#messages > .sender-row').filter({has:p.locator('.message-text', {hasText:text})});

test('sender runs reuse a photo, retain the original device name, and regroup after deletion', async t => {
  const {page:a, peer:b, errors} = await startFixture(t);
  const dev = (await api(a, '/api/v1/session')).device;
  await openView(a, 'settings');
  const saved = a.waitForResponse(r => r.url().endsWith('/devices/'+dev.id+'/name') && r.request().method()==='PUT' && r.ok());
  await a.locator('#profile-name').fill('Harbor'); await saved;
  await openView(a, 'timeline');
  await a.evaluate(async id => {
    const canvas=document.createElement('canvas'); canvas.width=canvas.height=128;
    const c=canvas.getContext('2d'); c.fillStyle='#2864c8'; c.fillRect(0,0,128,128);
    const body=await new Promise(resolve=>canvas.toBlob(resolve,'image/png'));
    const r=await fetch('/api/v1/devices/'+id+'/photo',{method:'PUT',headers:{Authorization:'Bearer '+localStorage.getItem('ferry_device_token'),'Content-Type':'image/png'},body});
    if(!r.ok)throw new Error('Photo upload failed');
  },dev.id);
  let reads=0;
  b.on('request',r=>{if(r.method()==='GET' && new URL(r.url()).pathname==='/api/v1/devices/'+dev.id+'/photo') reads++;});
  await sendText(a,'first in run'); await sendText(a,'second in run');
  await sendText(b,'other sender'); await sendText(a,'next run');
  await run(b,'next run').locator('.sender-avatar.has-photo').waitFor();
  assert.equal(await run(b,'first in run').locator('.sender-label').innerText(),'Harbor');
  assert.equal(await run(b,'second in run').locator('.sender-mark').count(),0);
  assert.equal(await run(b,'other sender').locator('.sender-mark').count(),1);
  assert.equal(reads,1,'one decoded photo serves all visible starts of that sender');
  assert.equal(await run(b,'first in run').locator('.message-source-icon').getAttribute('title'),'Harbor · '+dev.name);
  const original=await run(b,'first in run').getAttribute('data-message-id');
  await api(b,'/api/v1/messages/'+original,'DELETE');
  await run(b,'second in run').locator('.sender-avatar.has-photo').waitFor();
  assert.equal(await run(b,'second in run').locator('.sender-label').innerText(),'Harbor');
  for(const colorScheme of ['light','dark']){
    await b.emulateMedia({colorScheme}); await b.setViewportSize({width:390,height:780});
    assert.equal(await b.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true);
    const geometry=await run(b,'second in run').evaluate(el=>{
      const a=el.querySelector('.sender-avatar').getBoundingClientRect(), l=el.querySelector('.sender-label').getBoundingClientRect(), h=el.querySelector('.message-head').getBoundingClientRect();
      return {outside:a.right<=h.left, above:l.bottom<=h.top+.5, centre:Math.abs((a.top+a.bottom-l.top-l.bottom)/2)};
    });
    assert.equal(geometry.outside,true); assert.equal(geometry.above,true); assert.ok(geometry.centre<=2);
  }
  await api(a,'/api/v1/devices/'+dev.id+'/photo','DELETE');
  await sendText(a,'photo removed'); await run(b,'photo removed').waitFor();
  await b.waitForFunction(()=>document.querySelectorAll('#messages .sender-avatar.has-photo').length===0);
  assert.equal(await run(b,'second in run').locator('.sender-initial').innerText(),'H');
  assert.deepEqual(errors,[]);
});
