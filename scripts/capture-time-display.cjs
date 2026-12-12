// Direct captures of separately built upstream and feature binaries. No reconstructed UI.
// FERRY_CAPTURE_BEFORE_BIN=/tmp/ferry-before FERRY_CAPTURE_BEFORE_SOURCE=/path/to/upstream \
// FERRY_CAPTURE_AFTER_BIN=/tmp/ferry-after FERRY_CAPTURE_AFTER_SOURCE=/path/to/feature \
// FERRY_CAPTURE_AFTER_REVISION=<commit> FERRY_CAPTURE_OUT=/tmp/time-display-evidence \
// NODE_PATH=/path/to/driver/node_modules node scripts/capture-time-display.cjs
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {execFileSync} = require('node:child_process');
const {createHash} = require('node:crypto');
const {startFixture} = require('./web-test-fixture.cjs');
const baseline = 'ce377d0795f7665b83c8f5d5a668a06484d04855';
const output = path.resolve(process.env.FERRY_CAPTURE_OUT || '/tmp/ferry-time-display-evidence/web');
const variants = (process.env.FERRY_CAPTURE_VARIANTS || 'before,after').split(',');
const sources = {
  before:{revision:baseline,binary:process.env.FERRY_CAPTURE_BEFORE_BIN,source:process.env.FERRY_CAPTURE_BEFORE_SOURCE},
  after:{revision:process.env.FERRY_CAPTURE_AFTER_REVISION,binary:process.env.FERRY_CAPTURE_AFTER_BIN,source:process.env.FERRY_CAPTURE_AFTER_SOURCE},
};
const profiles = [
  {name:'desktop',viewport:{width:1280,height:900},hasTouch:false,isMobile:false},
  {name:'mobile',viewport:{width:390,height:844},hasTouch:true,isMobile:true},
];
const rows = [
  ['2026-01-01T00:30:00Z','Crossing plan: meet at the north pier.'],
  ['2026-03-08T06:59:00Z','Crossing notes just before the daylight-saving change.'],
  ['2026-03-08T07:00:00Z','Crossing schedule after the change: https://crossing.example.invalid/schedule'],
];
const ids = rows.map((_,i) => String(i+1).padStart(32,'0'));
const contexts = ['settings','timeline','favorites','search','tags','types'];
const roots = {timeline:'#messages',favorites:'#favorites-results',search:'#search-results',tags:'#timeline-filter-results',types:'#timeline-filter-results'};
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
let manifest;
async function persist() {
  await fs.writeFile(path.join(output,'manifest.json.tmp'), JSON.stringify(manifest,null,2)+'\n');
  await fs.rename(path.join(output,'manifest.json.tmp'),path.join(output,'manifest.json'));
}
function seedStore(dir) {
  execFileSync('python3',['-c',
    "import sqlite3,sys,json\nwith sqlite3.connect(sys.argv[1]) as db:\n for i,(stamp,text) in enumerate(json.loads(sys.argv[2])):\n  db.execute(\"INSERT INTO messages(id,kind,sender_name,sender_kind,text_body,created_at,timeline_id) VALUES(?, 'text', 'iPhone fixture', 'iphone', ?, ?, 'default')\", (format(i+1,'032x'),text,stamp))",
    path.join(dir,'ferry.db'),JSON.stringify(rows)]);
}
async function api(page, pathname, method, body) {
  return page.evaluate(async ({pathname,method,body}) => {
    const r = await fetch(pathname,{method,headers:{Authorization:'Bearer '+localStorage.getItem('ferry_device_token'),'Content-Type':'application/json'},body:JSON.stringify(body)});
    return {status:r.status,body:await r.json()};
  },{pathname,method,body});
}
async function seed(page) {
  const tag = await api(page,'/api/v1/tags','POST',{name:'Crossing',color:'teal',scope:'all'});
  assert.equal(tag.status,201);
  assert.equal((await api(page,'/api/v1/messages/tags','POST',{message_ids:ids,add:[tag.body.id],remove:[]})).status,200);
  for (const id of ids) assert.equal((await api(page,'/api/v1/messages/'+id+'/favorite','PUT',{favorite:true})).status,200);
  return tag.body.id;
}
async function resting(page) {
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(250);
}
async function align(page, selector) {
  await page.locator(selector).evaluate(el => el.scrollIntoView({block:'start',behavior:'instant'}));
}
async function enter(page, context, tag) {
  await page.goto(new URL('/',page.url()).href);
  await page.locator('#composer').waitFor();
  await page.locator('#messages article').first().waitFor();
  if (context === 'settings') {
    await page.locator('#settings-button').click();
    await align(page,'#appearance-title');
  } else if (context === 'favorites') await page.locator('#chat-favorites').click();
  else if (context === 'search') {
    await page.locator('#chat-search').click(); await page.locator('#search-query').fill('Crossing'); await page.locator('#search-submit').click();
  } else if (context === 'tags' || context === 'types') {
    const control = context === 'tags' ? '#timeline-tag-filter' : '#timeline-filter';
    await page.locator(control).click();
    await page.locator(control+'-menu [data-value="'+(context === 'tags' ? tag : 'link')+'"]').click();
    await page.keyboard.press('Escape');
  }
  if (context !== 'settings') {
    const expected = context === 'types' ? 1 : 3;
    await page.waitForFunction(({root,expected}) => document.querySelectorAll(root+' article.message').length === expected,{root:roots[context],expected});
    await page.locator(roots[context]+' article.message').first().scrollIntoViewIfNeeded();
  }
  await resting(page);
}
async function identity(source, binary) {
  const files = [];
  async function visit(dir) {
    for (const e of (await fs.readdir(dir,{withFileTypes:true})).sort((a,b)=>a.name.localeCompare(b.name,'en'))) {
      const filename = path.join(dir,e.name);
      if (e.isDirectory()) await visit(filename);
      else if (e.isFile()) {const bytes = await fs.readFile(filename);files.push({path:path.relative(source,filename),bytes:bytes.length,sha256:digest(bytes)});}
    }
  }
  await visit(path.join(source,'internal/webui/assets'));
  files.sort((a,b)=>a.path.localeCompare(b.path,'en'));
  return {binarySha256:digest(await fs.readFile(binary)),webAssetsSha256:digest(files.map(f=>f.path+'\0'+f.sha256+'\n').join('')),assets:files};
}
async function capture(page,variant,profile,theme,context,state,paired) {
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth > innerWidth),false);
  await resting(page);
  const file = variant+'/'+[profile.name,theme,context,state].join('-')+'.png';
  const filename = path.join(output,file);
  await page.screenshot({path:filename,animations:'disabled',caret:'hide'});
  const bytes = await fs.readFile(filename);
  manifest.screenshots.push({file,variant,profile:profile.name,theme,context,state,paired,viewport:profile.viewport,
    png:{width:bytes.readUInt32BE(16),height:bytes.readUInt32BE(20)},bytes:bytes.length,sha256:digest(bytes),
    visibleTimes:await page.locator((roots[context] || '#time-display-settings')+' time').allTextContents()});
  await persist(); console.log('Captured '+file);
}
async function run(variant,profile) {
  process.env.FERRY_BIN = sources[variant].binary;
  const cleanups = [];
  const resource = {variant,profile:profile.name,startedAt:new Date().toISOString(),closed:false};
  manifest.resources.push(resource);
  try {
    const {page,errors,previewRequests} = await startFixture({after:work=>cleanups.push(work)},null,null,{
      seedStore,contextOptions:{viewport:profile.viewport,hasTouch:profile.hasTouch,isMobile:profile.isMobile,locale:'en-GB',timezoneId:'America/Sao_Paulo',reducedMotion:'reduce'},
    });
    page.setDefaultTimeout(15000);
    resource.browserVersion = page.context().browser().version();
    const tag = await seed(page);
    for (const theme of ['light','dark']) {
      await page.evaluate(theme=>{
        localStorage.setItem('ferry.web.v1.theme',JSON.stringify(theme));
        localStorage.setItem('ferry.web.v1.custom-time-zone','false');
      },theme);
      for (const context of contexts) {
        await enter(page,context,tag);
        if (variant==='after' && context==='settings') await page.locator('#default-time-zone:enabled').waitFor();
        await capture(page,variant,profile,theme,context,'comparison',true);
      }
      if (variant==='after') {
        await enter(page,'settings',tag); await page.locator('#default-time-zone:enabled').waitFor();
        await align(page,'#time-display-settings');
        await capture(page,variant,profile,theme,'settings','server-default',false);
        await page.locator('#custom-time-zone').check();
        await page.locator('#device-time-zone').selectOption('America/New_York');
        await enter(page,'settings',tag); await page.locator('#default-time-zone:enabled').waitFor();
        await align(page,'#time-display-settings');
        await capture(page,variant,profile,theme,'settings','device-override',false);
        if (profile.name==='mobile') {
          const small = {...profile,name:'small',viewport:{width:320,height:760}};
          await page.setViewportSize(small.viewport); await align(page,'#time-display-settings');
          await capture(page,variant,small,theme,'settings','device-override',false);
          await page.setViewportSize(profile.viewport);
        }
        await enter(page,'timeline',tag);
        const times = await page.locator('#messages article time').allTextContents();
        assert.deepEqual(times,['19:30','01:59','03:00']);
        await capture(page,variant,profile,theme,'timeline','new-york-midnight-dst',false);
      }
      assert.deepEqual(errors,[]);
    }
    resource.browserErrors=errors;resource.interceptedPreviewRequests=previewRequests.length;
  } finally {
    for (const work of cleanups.reverse()) await work();
    resource.closed=true;resource.finishedAt=new Date().toISOString();await persist();
  }
}
async function main() {
  assert.ok(variants.every(v=>['before','after'].includes(v)));
  await fs.mkdir(output,{recursive:true});
  try {manifest=JSON.parse(await fs.readFile(path.join(output,'manifest.json'),'utf8'));} catch(e) {if(e.code!=='ENOENT')throw e;}
  manifest ||= {schema:1,baseline,sources:{},screenshots:[],resources:[]};
  manifest.complete=false;delete manifest.failure;
  manifest.captureScriptSha256=digest(await fs.readFile(__filename));
  manifest.fixture={timeZone:'America/Sao_Paulo',locale:'en-GB',rows,sha256:digest(JSON.stringify(rows))};
  const driver=process.env.FERRY_BROWSER_DRIVER || 'playwright';
  manifest.driver={name:driver,version:require(driver+'/package.json').version,chromium:process.env.FERRY_CHROMIUM || 'bundled'};
  manifest.notes=[
    'Direct browser captures of independent packaged Ferry servers. No page markup, CSS or image pixels are replaced.',
    'Before is the pinned upstream, using its original OS display timezone. After follows the server default UTC unless an override is explicitly shown.',
    'Both binaries use the same fixed UTC fixture. Tags and favorites are assigned through their real APIs.',
    'Comparison states have matching upstream/after captures. New settings details and New York midnight/DST are after-only demonstrations.',
    'Desktop and mobile browser viewports are Web evidence, not native Android/iOS evidence.',
  ];
  for (const variant of variants) {
    const source=sources[variant];assert.ok(source.binary&&source.source&&source.revision,'Missing '+variant+' source');
    manifest.sources[variant]={revision:source.revision,captureScriptSha256:manifest.captureScriptSha256,...await identity(source.source,source.binary)};
    manifest.screenshots=manifest.screenshots.filter(x=>x.variant!==variant);manifest.resources=manifest.resources.filter(x=>x.variant!==variant);
    await fs.mkdir(path.join(output,variant),{recursive:true});await persist();
    for (const profile of profiles) await run(variant,profile);
  }
  manifest.complete=manifest.screenshots.filter(x=>x.variant==='before').length===24 && manifest.screenshots.filter(x=>x.variant==='after').length===38;
  manifest.finishedAt=new Date().toISOString();await persist();
  console.log(JSON.stringify({complete:manifest.complete,screenshots:manifest.screenshots.length}));
}
main().catch(async error=>{if(manifest){manifest.failure={message:error.message,stack:error.stack};await persist();}console.error(error);process.exitCode=1;});
