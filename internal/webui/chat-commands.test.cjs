// Exercise the command layer independently of the later Agent settings/timeline activation.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
async function fixture(t) {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM});
  t.after(()=>browser.close());
  const page=await browser.newPage();
  const html=fs.readFileSync(path.join(__dirname,'assets/index.html'),'utf8');
  const start=html.indexOf('<div id="interaction-bar"'), end=html.indexOf('<div class="send-progress"',start);
  await page.setContent(html.slice(start,end)+'<input id="draft"><button id="submit">Send</button><article id="original"></article>');
  for(const name of ['turn-activity.js','timeline-interactions.js']) await page.addScriptTag({path:path.join(__dirname,'assets',name)});
  await page.evaluate(()=>{
    const signal=new AbortController().signal, input=document.getElementById('draft'), send=document.getElementById('submit');
    window.FerryExport={bounded:(signal,fn)=>fn(signal)};
    window.responseError=async r=>new Error('Rejected '+r.status);
    const c=window.scope={room:'a'.repeat(32),active:true,ordinary:false,blocked:false,files:0,visit:1,signal,
      cap:{can_operate:true,online:true,timeline_id:'a'.repeat(32),revision:'r1',commands:[{command:'/status',description:'Show status'},{command:'/stop',description:'Stop queued work'}]}};
    window.calls=[]; window.uncertain=false; window.lastID='';
    const quote={state:null,sync:()=>true,clear:()=>{},reset:()=>{},sourceChanged:()=>{},action:()=>null};
    const ui=window.commands=createTimelineInteractions({context:()=>c,quote,input,send,currentRow:()=>null,
      changed:()=>{send.disabled=false;ui.sync();},prefill:text=>{input.value=text;ui.sync();},
      accepted:()=>{input.value='';},recheck:()=>{},lostSession:()=>{},
      request:async(url,options)=>{
        const body=options.body && JSON.parse(options.body); window.calls.push({url,method:options.method,body});
        if(body)window.lastID=body.id;
        if(window.uncertain && options.method==='POST')throw new TypeError('Connection lost');
        return new Response(JSON.stringify({id:body?.id || window.lastID,state:'queued'}),{status:200,headers:{'Content-Type':'application/json'}});
      }});
    input.addEventListener('input',()=>{ui.inputChanged();ui.sync();});
    send.onclick=()=>ui.sendDraft(); ui.sync();
  });
  return page;
}
test('commands only fill a draft; Send distinguishes a negotiated command from literal slash text',async t=>{
  const p=await fixture(t);
  await p.locator('#interaction-commands').click();
  await p.locator('#interaction-menu button').filter({hasText:'/status'}).click();
  assert.equal(await p.locator('#draft').inputValue(),'/status');
  assert.deepEqual(await p.evaluate(()=>calls),[]);
  await p.locator('#submit').click();
  await p.waitForFunction(()=>calls.length===1 && document.getElementById('draft').value==='');
  assert.equal((await p.evaluate(()=>calls))[0].body.kind,'command');
  await p.locator('#draft').fill('/not-advertised text');
  await p.locator('#submit').click();
  await p.waitForFunction(()=>calls.length===2 && document.getElementById('draft').value==='');
  assert.deepEqual((await p.evaluate(()=>calls))[1].body.text,'/not-advertised text');
  assert.equal((await p.evaluate(()=>calls))[1].body.kind,'prompt');
  await p.evaluate(()=>{scope.cap.revision='r2';scope.cap.online=false;commands.sync();});
  await p.locator('#draft').fill('/stop');
  assert.equal(await p.locator('#submit').isDisabled(),true);
  assert.equal((await p.evaluate(()=>calls)).length,2);
});
test('an uncertain turn is reconciled by GET with the same ID and is never submitted again',async t=>{
  const p=await fixture(t);
  await p.evaluate(()=>{window.uncertain=true;});
  await p.locator('#draft').fill('Keep this draft');
  await p.locator('#submit').click();
  await p.locator('#interaction-check').waitFor();
  assert.equal(await p.locator('#draft').inputValue(),'Keep this draft');
  assert.equal(await p.locator('#submit').isDisabled(),true);
  await p.locator('#interaction-check').click();
  await p.waitForFunction(()=>calls.length===2 && document.getElementById('draft').value==='');
  const calls=await p.evaluate(()=>window.calls);
  assert.deepEqual(calls.map(c=>c.method),['POST','GET']);
  assert.ok(calls[1].url.endsWith('/'+calls[0].body.id));
});
