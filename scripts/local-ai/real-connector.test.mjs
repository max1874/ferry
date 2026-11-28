// Run with explicit paths to the just-built Ferry and the connector's source CLI.
// No ambient device/provider credentials, personal Pi settings, plugins, tools or Telegram.
import test from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {randomBytes} from 'node:crypto';
import {once} from 'node:events';
import {mkdtemp, mkdir, rm, writeFile} from 'node:fs/promises';
import http from 'node:http';
import net from 'node:net';
import path from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
const hex = () => randomBytes(16).toString('hex');
const textOf = m => typeof m.content === 'string' ? m.content : m.content.filter(p=>p.type==='text').map(p=>p.text).join('');
async function until(fn, name, timeout=15000) {
  const end = Date.now()+timeout;
  for (;;) { const v=await fn(); if (v) return v; if (Date.now()>end) throw Error(`Timed out: ${name}`); await delay(75); }
}
function child(exec,args,options) {
  const p=spawn(exec,args,{...options,stdio:['ignore','ignore','pipe']});
  let log=''; p.stderr.on('data',b=>{ log=(log+b).slice(-1024); });
  const stopped=once(p,'exit');
  return {p,stopped,startedAt:address=>log.includes(`listening on ${address}\n`),
    async stop(){ if (p.exitCode===null && !p.signalCode) p.kill(); await stopped; }};
}
async function addressOf(s){ s.listen(0,'127.0.0.1'); await once(s,'listening'); return `127.0.0.1:${s.address().port}`; }
function verify(r,...codes){assert.ok(codes.includes(r.status),`Expected ${codes.join('/')}; received ${r.status} ${r.json?.error?.code||''}`);return r.json;}

test('packaged Ferry → exclusive Pi session → local streaming provider; status, one-shot buttons, context and control', {timeout:120000},async t=>{
  const bin=process.env.FERRY_BIN, cli=process.env.FERRY_AGENT_CLI;
  assert.ok(path.isAbsolute(bin||'')); assert.ok(path.isAbsolute(cli||''));
  // The connector requires a private ownership chain. A project TMPDIR may
  // have a group-writable workspace ancestor even when the test leaf is 0700.
  const dir=await mkdtemp('/tmp/ferry-ai-contract-');
  const calls=[]; let server,connector,provider;
  t.after(async()=>{try{await connector?.stop();}finally{try{await server?.stop();}finally{if(provider){provider.closeAllConnections(); await new Promise(r=>provider.close(r));} await rm(dir,{recursive:true,force:true});}}});
  provider=http.createServer(async (req,res)=>{
    if(req.url!=='/v1/chat/completions' || req.method!=='POST') {res.writeHead(404).end();return;}
    let body=''; for await(const part of req) body+=part;
    const input=JSON.parse(body), messages=input.messages; calls.push(messages);
    const last=textOf(messages.at(-1));
    const answer=last.includes('Make it shorter')?'Short reply.':'Done.\n<!-- telegram_button [[{Details|Show details}{Shorter|Make it shorter}]] -->';
    const chunk=(delta,finish_reason=null)=>`data: ${JSON.stringify({id:'chatcmpl-fixture',object:'chat.completion.chunk',created:1,model:'fixture',choices:[{index:0,delta,finish_reason}]})}\n\n`;
    res.writeHead(200,{'Content-Type':'text/event-stream','Cache-Control':'no-store'}); res.write(chunk({role:'assistant'}));
    if(last.includes('Hold the stream'))return; // Kept in-flight until the exclusive Pi session aborts.
    res.end(chunk({content:answer})+chunk({},'stop')+'data: [DONE]\n\n');
  });
  const model=`http://${await addressOf(provider)}`;
  const probe=net.createServer(), address=await addressOf(probe); await new Promise(r=>probe.close(r));
  const origin=`http://${address}`, env={PATH:process.env.PATH,LANG:'C.UTF-8',HOME:dir,TMPDIR:dir,XDG_CONFIG_HOME:dir,PI_CODING_AGENT_DIR:path.join(dir,'empty-pi')};
  async function boot(operators=''){
    server=child(bin,['-listen',address,'-data-dir',path.join(dir,'ferry')],{cwd:dir,env:{...env,FERRY_AI_OPERATOR_DEVICE_IDS:operators}});
    await until(()=>{assert.equal(server.p.exitCode,null,'Disposable Ferry exited during startup');return server.startedAt(address);},'owned Ferry bind');
  }
  async function api(route,token,method='GET',body){
    const r=await fetch(origin+`/api/v1${route}`,{redirect:'error',method,headers:{...(token&&{Authorization:`Bearer ${token}`}),...(body&&{'Content-Type':'application/json'})},body:JSON.stringify(body)});
    return {status:r.status,json:r.status===204?null:await r.json()};
  }
  await boot();
  const join=async name=>verify(await api('/access/join',null,'POST',{device_name:name,password:''}),201);
  const owner=await join('Desktop fixture'), phone=await join('Phone fixture');
  await server.stop(); await boot(`${owner.device.id},${phone.device.id}`);
  const state=async()=>verify(await api('/settings/local-ai',owner.token),200);
  const base=await state(); assert.equal(base.enabled,false);
  const settings=verify(await api('/settings/local-ai',owner.token,'PUT',{enabled:true,revision:base.revision}),200), tag=settings.timeline_id;
  const grant=verify(await api('/settings/integrations',owner.token,'POST',{name:'Private fixture',scope:'ai_bridge',timeline_id:tag}),201);
  const issued=grant.token; assert.equal(typeof issued,'string'); // never print a bearer on failure
  await mkdir(path.join(dir,'key'),{mode:0o700}); const tokenFile=path.join(dir,'key','bridge.token'); await writeFile(tokenFile,issued,{mode:0o600});
  connector=child(process.execPath,[cli,'--ferry-origin',origin,'--token-file',tokenFile,'--model-origin',model,'--model-id','fixture'],{cwd:dir,env});
  await until(async()=>{assert.equal(connector.p.exitCode,null,'Connector exited before registration');return (await state()).online;},'connector registered');
  const root=`/timelines/${tag}`, revision=(await state()).revision;
  const submit=async(kind,value,token=owner.token)=>{
    const b={id:hex(),revision,kind,...kind==='action'?{callback_data:value}:{text:value}};
    return verify(await api(root+'/interactions',token,'POST',b),200,201,202);
  };
  const history=async()=>verify(await api(root+'/messages',owner.token),200).messages;
  const receipt=async (job,ownerToken=owner.token)=>verify(await api(root+'/interactions/'+job.id,ownerToken),200);
  const done=(job,token)=>until(async()=>{const v=await receipt(job,token);if(v.state==='failed') throw Error('Job reported failure');return v.state==='completed'&&v;},'completed receipt');
  verify(await api('/messages/text',phone.token,'POST',{text:'/status'}),201);
  const status=await submit('command','/status'); await done(status);
  assert.equal(calls.length,0); assert.ok((await history()).some(m=>m.agent && /idle/i.test(m.text)));
  const first=await submit('prompt','Two options, please.'); await done(first);
  const firstReply=(await history()).find(m=>m.agent&&m.text==='Done.');assert.ok(firstReply);
  assert.equal(calls.length,1); const keys=firstReply.reply_markup.inline_keyboard.flat();assert.deepEqual(keys.map(b=>b.text),['Details','Shorter']);
  const b=keys[1].callback_data;
  const [a,c]=await Promise.all([owner,phone].map(d=>api(root+'/interactions',d.token,'POST',{id:hex(),revision,kind:'action',callback_data:b})));
  const wins=[a,c].filter(r=>r.status>=200&&r.status<300);assert.equal(wins.length,1);assert.ok([404,409,410].includes((a===wins[0]?c:a).status));
  await done(wins[0].json,a===wins[0]?owner.token:phone.token);
  assert.equal(calls.length,2);
  const userTurns=calls[1].filter(m=>m.role==='user').map(textOf);
  assert.deepEqual(userTurns,['Two options, please.','Make it shorter'],'click must dispatch the registered follow-up in the same session');
  assert.ok((await history()).some(m=>m.agent&&m.text==='Short reply.'));
  const hold=await submit('prompt','Hold the stream');await until(()=>calls.length===3,'running third local model turn');
  const waiting=await submit('prompt','Must not run after stop.');const stop=await submit('command','/stop');await done(stop);
  await until(async()=>['cancelled','failed','completed'].includes((await receipt(hold)).state),'active run stopped');
  assert.equal((await receipt(waiting)).state,'cancelled');assert.equal(calls.length,3);
  assert.ok(!calls.some(seq=>seq.some(m=>m.role==='user'&&textOf(m)==='Must not run after stop.')));
  const secondHold=await submit('prompt','Hold the stream for abort');await until(()=>calls.length===4,'running fourth local model turn');
  const kept=await submit('prompt','This turn must survive abort.');const abort=await submit('command','/abort');await done(abort);await done(kept);
  assert.equal(calls.length,5);assert.equal(textOf(calls.at(-1).at(-1)),'This turn must survive abort.');
  assert.ok(['cancelled','failed','completed'].includes((await receipt(secondHold)).state));
  if(process.env.FERRY_BROWSER_DRIVER) {
    const {verifyBrowserRoundTrip}=await import('./two-browsers.mjs');
    await verifyBrowserRoundTrip({origin,tag,owner,phone,calls});
  }
  const current=await state(); const disabled=verify(await api('/settings/local-ai',owner.token,'PUT',{enabled:false,revision:current.revision}),200);
  assert.equal(disabled.online,false);assert.equal(disabled.timeline_id,tag);assert.ok((await history()).some(m=>m.text==='Short reply.'));
});
