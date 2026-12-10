// Packaged app geometry at the matched source viewport; no renderer or CSS injection.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {randomBytes} = require('node:crypto');
const {startFixture} = require('./web-test-fixture.cjs');

test('Empty timelines keep the source guide and bottom composer across ordinary, Agent and mobile views', async t => {
  const {page, errors} = await startFixture(t, null, null, {contextOptions:{viewport:{width:1280,height:840},colorScheme:'light',reducedMotion:'reduce',locale:'en-US',timezoneId:'UTC'}});
  const near = (actual, expected, label) => assert.ok(Math.abs(actual-expected)<=1, `${label}: expected ${expected}, got ${actual}`);
  async function geometry() {
    await page.locator('#welcome').waitFor();await page.locator('#welcome-guide').waitFor();
    await page.evaluate(async()=>{await document.fonts.ready;for(let n=0;n<4;n++)await new Promise(requestAnimationFrame);});
    return {logo:await page.locator('#welcome .welcome-mark').boundingBox(),guide:await page.locator('#welcome-guide').boundingBox(),composer:await page.locator('#composer').boundingBox()};
  }
  const ordinary = await geometry();
  // The frozen source leaves the ordinary draft at the bottom, just like Agent.
  near(ordinary.logo.y,295,'ordinary logo top');near(ordinary.composer.y+ordinary.composer.height,832,'ordinary composer bottom');
  assert.ok(ordinary.guide.y+ordinary.guide.height<ordinary.composer.y,'ordinary guide and composer must not overlap');
  await page.setViewportSize({width:320,height:840});
  const ordinaryMobile=await geometry();
  assert.ok(ordinaryMobile.composer.y+ordinaryMobile.composer.height>=828 && ordinaryMobile.composer.y+ordinaryMobile.composer.height<=840,'mobile draft must stay at the bottom of the viewport');
  assert.ok(ordinaryMobile.guide.y+ordinaryMobile.guide.height<ordinaryMobile.composer.y,'mobile guide and composer must not overlap');
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true,'ordinary mobile must not overflow horizontally');
  await page.setViewportSize({width:1280,height:840});
  await page.locator('#settings-button').click();
  await page.locator('#ai-enabled:enabled').check();await page.locator('#ai-open').waitFor();
  await page.locator('#ai-token').click();await page.locator('#integration-apply').click();
  await page.locator('#integration-secret').waitFor();const bridge=await page.locator('#integration-secret').inputValue();
  assert.ok(/^ferry_int_[A-Za-z0-9_-]{43}$/.test(bridge));
  await page.locator('#integration-done').click();await page.locator('#integration-close').click();
  const response=await fetch(new URL('/api/v1/ai/claim',page.url()),{method:'POST',headers:{Authorization:'Bearer '+bridge,'Content-Type':'application/json'},body:JSON.stringify({client_id:randomBytes(16).toString('hex'),busy:false,controls_version:2})});
  assert.equal(response.status,200);assert.equal((await response.json()).job,null);
  await page.locator('#ai-open').click();await page.locator('#composer-controls:enabled').waitFor({state:'attached'});
  await page.locator('#welcome-guide p').filter({hasText:'Write to your AI connector'}).waitFor();
  const agent=await geometry();
  // These bounds are the frozen source application's rendered 1280x840 light state.
  near(agent.logo.y,295,'Agent logo top');near(agent.composer.y+agent.composer.height,832,'Agent composer bottom');
  assert.ok(agent.guide.y>=agent.logo.y+agent.logo.height && agent.guide.y+agent.guide.height<agent.composer.y,'guide and composer must not overlap');
  await page.locator('#interaction-commands:enabled').click();await page.locator('#interaction-menu').waitFor();
  const open=await geometry(),menu=await page.locator('#interaction-menu').boundingBox();
  near(open.logo.y,agent.logo.y,'opening Commands must not move the guide');near(open.composer.y,agent.composer.y,'opening Commands must not move the composer');
  assert.ok(menu.y>=0 && menu.y+menu.height<=agent.composer.y,'Commands must fit above the bottom composer');
  await page.locator('#text').press('Escape');
  await page.setViewportSize({width:320,height:840});
  const agentMobile=await geometry();
  near(agentMobile.logo.y,ordinaryMobile.logo.y,'Agent mobile logo top');near(agentMobile.composer.y+agentMobile.composer.height,ordinaryMobile.composer.y+ordinaryMobile.composer.height,'Agent mobile composer bottom');
  assert.ok(agentMobile.guide.y+agentMobile.guide.height<agentMobile.composer.y,'Agent mobile guide and composer must not overlap');
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true,'Agent mobile must not overflow horizontally');
  await page.setViewportSize({width:1280,height:840});
  await page.locator('#timeline-select').selectOption('default');await page.waitForURL(u=>u.searchParams.get('timeline')==='default');
  await page.locator('#composer-controls:enabled').waitFor({state:'attached'});
  assert.equal(await page.locator('#timeline-select').inputValue(),'default');
  const restored=await geometry();near(restored.logo.y,ordinary.logo.y,'ordinary guide after leaving Agent');near(restored.composer.y,ordinary.composer.y,'ordinary composer after leaving Agent');
  t.diagnostic(JSON.stringify({viewport:{width:1280,height:840},theme:'light',ordinary,agent,commands:{...open,menu},restored,mobile:{viewport:{width:320,height:840},ordinary:ordinaryMobile,agent:agentMobile}}));
  assert.deepEqual(errors,[]);
});
