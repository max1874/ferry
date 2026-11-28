// Optional disposable Chromium clients for the actual Ferry/connector/model fixture.
import {createRequire} from 'node:module';
import path from 'node:path';
import assert from 'node:assert/strict';
const require=createRequire(import.meta.url);
export async function verifyBrowserRoundTrip({origin,tag,owner,phone,calls}) {
  const {chromium}=require(process.env.FERRY_BROWSER_DRIVER), before=calls.length;
  const errors=[];
  const browser=await chromium.launch({headless:true,executablePath:process.env.FERRY_CHROMIUM,args:['--disable-background-networking','--disable-component-update','--dns-prefetch-disable','--disable-quic','--proxy-server=http://127.0.0.1:1','--proxy-bypass-list=127.0.0.1','--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1']});
  async function pageFor(token,phoneMode) {
    const ctx=await browser.newContext({viewport:phoneMode?{width:390,height:780}:{width:1280,height:840},hasTouch:!!phoneMode,isMobile:!!phoneMode,reducedMotion:'reduce',serviceWorkers:'block'});
    await ctx.route(url=>url.origin!==origin,route=>{errors.push('Unexpected external navigation or resource');return route.abort();});
    await ctx.addInitScript(({origin,token})=>{if(location.origin===origin)localStorage.setItem('ferry_device_token',token);},{origin,token});
    const page=await ctx.newPage();page.on('pageerror',e=>errors.push(e.message));await page.goto(`${origin}/?timeline=${tag}`);await page.locator('#composer').waitFor();return page;
  }
  try {
    const desk=await pageFor(owner.token,false), mobile=await pageFor(phone.token,true), articles=p=>p.locator('#messages article');
    const send=async (p,text)=>{await p.bringToFront();await p.locator('#text').fill(text);const ack=p.waitForResponse(r=>r.url().endsWith('/interactions')&&r.request().method()==='POST');await p.locator('#send').click();assert.ok((await ack).ok());};
    const initial=await articles(mobile).filter({hasText:'Done.'}).count();
    await send(mobile,'Please give me two options from the phone.');
    await mobile.waitForFunction(n=>[...document.querySelectorAll('#messages article .message-text')].filter(el=>el.textContent==='Done.').length>n,initial);
    const newest=articles(mobile).filter({hasText:'Done.'}).last();await newest.getByRole('button',{name:'Shorter',exact:true}).waitFor();
    await desk.bringToFront();const latest=articles(desk).filter({hasText:'Done.'}).last();
    await desk.waitForFunction(n=>[...document.querySelectorAll('#messages article .message-text')].filter(el=>el.textContent==='Done.').length>n,initial);
    const shared=await newest.getAttribute('data-message-id');assert.equal(await latest.getAttribute('data-message-id'),shared);
    assert.equal(calls.length,before+1);
    if(process.env.FERRY_SCREENSHOTS){await latest.scrollIntoViewIfNeeded();await desk.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'pi-session-desktop.png')});}
    const oldShort=await articles(mobile).filter({hasText:'Short reply.'}).count();await mobile.bringToFront();
    if(process.env.FERRY_SCREENSHOTS){await newest.scrollIntoViewIfNeeded();await mobile.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'pi-session-phone.png')});}
    await newest.getByRole('button',{name:'Shorter',exact:true}).tap();
    await mobile.waitForFunction(n=>[...document.querySelectorAll('#messages article .message-text')].filter(el=>el.textContent==='Short reply.').length>n,oldShort);
    assert.equal(calls.length,before+2);
    const statuses=articles(mobile).filter({hasText:/Dedicated local Pi session: idle/}), count=await statuses.count();
    await send(mobile,'/status');const queueButton=statuses.nth(count).getByRole('button',{name:'Queue',exact:true});
    await queueButton.tap();await mobile.locator('#messages .message-text').filter({hasText:/^Waiting turns: 0\.$/}).waitFor();
    assert.equal(calls.length,before+2,'neither /status nor its Queue button may invoke the provider');assert.equal(await mobile.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true);assert.deepEqual(errors,[]);
  } finally {await browser.close();}
}
