// Real isolated Chromium clients, separate authenticated cookie jars. No API
// stubs, browser storage exports, screenshots, trace collection, or raw logs.
import {chromium} from 'playwright';
import {createInterface} from 'node:readline';
import {randomUUID} from 'node:crypto';
import assert from 'node:assert/strict';
import * as df from './forest.mjs';
const input=createInterface({input:process.stdin});
const lines=input[Symbol.asyncIterator]();
input.on('close',()=>{if(browser)void browser.close();});
const read=async()=>JSON.parse((await lines.next()).value);
const tell=x=>process.stdout.write(JSON.stringify(x)+'\n');
let stage='input',browser;
const diagnostic={},counts={deniedNative:0,disabledControls:0,acceptedCommands:0};
async function step(op,fields={}) {
  stage=op;tell({op,...fields});const reply=await read();assert(reply.ok);return reply;
}
const delay=ms=>new Promise(r=>setTimeout(r,ms));
const button=(page,op)=>page.locator(`[data-action="${op}"]`);
async function sdk(actor,rev,op,kind) {
  stage='effect-'+kind;
  for(let i=0;i<60;i++) {
    tell({op:'effects'});const rows=(await read()).effects;
    if(rows.some(([a,r,o,k])=>a===actor&&r===rev&&o===op&&k===kind))return;
    await delay(150);
  }
  throw Error('missing effect');
}
async function mirror(tab,mode,rev,refresh=true) {
  stage='mirror-'+mode+'-'+rev;
  if(refresh)await button(tab,'refresh').click();
  await tab.locator(`[data-m9-root][data-owner-mode="${mode}"][data-claim-rev="${rev}"]`).waitFor();
  await tab.locator('button[data-action="refresh"]:enabled').waitFor();
  assert.equal(await tab.locator('[data-m9-error]').count(),0);
  assert.equal(await tab.getByTestId('chat-input').getAttribute('contenteditable'),String(mode==='owner'));
  for(const [id,op] of [['submit-button','send'],['stop-button','pause'],['play-button','run']]) {
    assert.equal(await tab.getByTestId(id).getAttribute('data-action'),op);
  }
  counts.nativeChatComponents=4;
  if(mode==='reader'||mode==='owner') {
    const who=rev===3?'second':'first';assert((await tab.locator('[data-m9-owner]').innerText()).includes(who));
  }
  if(mode!=='owner') {
    await tab.locator('[data-m9-readonly-guidance]').waitFor();
    for(const op of ['send','pause','interrupt','run']) {
      assert(await button(tab,op).isDisabled());counts.disabledControls++;
    }
  } else {
    for(const op of ['pause','interrupt','run'])assert(await button(tab,op).isEnabled());
  }
}
async function command(tab,actor,rev,op,text) {
  stage='command-'+op+'-'+rev;
  if(op==='events')await tab.locator('[data-m9-composer]').fill(text);
  const response=tab.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/'+op));
  await button(tab,op==='events'?'send':op).click();
  const resp=await response;diagnostic.commandStatus=resp.status();assert(resp.ok());
  const headers=resp.request().headers();assert.equal(headers['x-df-claim-rev'],String(rev));
  const key=headers['x-df-command-id'];assert.match(key,/^[a-f0-9-]{36}$/);
  await sdk(actor,rev,op,op==='events'?'append':op);
  if(op==='events') {
    await sdk(actor,rev,op,'run');stage='event-'+rev;
    await tab.locator('[data-event-kind="user-message"]').filter({hasText:text}).waitFor();
  }
  await tab.locator('button[data-action="refresh"]:enabled').waitFor();
  assert.equal(await tab.locator('[data-m9-error]').count(),0);
  counts.acceptedCommands++;
  return key;
}
async function deny(tab,op,pin,key=randomUUID(),extra={},other=null) {
  stage='deny-'+op;
  const code=await tab.evaluate(async ({op,pin,key,extra,other})=>{
    const response=await fetch('/api/df-m9/login-token',{credentials:'include',cache:'no-store'});
    if(!response.ok)return -1;
    const {token}=await response.json();
    const headers={'Content-Type':'application/json','Authorization':'Bearer '+token,'X-DF-Command-Id':key,...extra};
    if(pin!==null)headers['X-DF-Claim-Rev']=String(pin);
    const target=other?'/conversations/'+other:location.pathname;
    return (await fetch('/api'+target+'/'+op,{method:'POST',headers,credentials:'omit',redirect:'error',
      body:JSON.stringify(op==='events'?{role:'user',content:[{type:'text',text:'refused'}],run:false}:{})})).status;
  },{op,pin,key,extra,other});
  diagnostic.denialStatus=code;assert.equal(code,403);counts.deniedNative++;
}
async function denials(tab,pin) {
  for(const op of ['events','pause','interrupt','run'])await deny(tab,op,pin);
}
async function wire(page,hello,frame) {
  return page.evaluate(({hello,frame})=>new Promise((resolve,reject)=>{
    const ws=new WebSocket('wss://'+location.host+'/dark-forest/stream');
    const timer=setTimeout(()=>{ws.close();reject(Error('wire deadline'));},8000);
    ws.onopen=()=>ws.send(JSON.stringify(hello));
    ws.onmessage=e=>{
      const x=JSON.parse(e.data);
      if(x.type==='m3.choices')ws.send(JSON.stringify(frame));
      if(x.commandId===frame.commandId&&['result','m3.result','m3.rejected'].includes(x.type)) {
        clearTimeout(timer);ws.close();resolve(x);
      }
    };
  }),{hello,frame});
}
try {
  const {forest,canvas,users,pin}=await read();
  assert.notEqual(forest,canvas);
  for(const url of [forest,canvas])assert.match(url,/^https:\/\/127\.0\.0\.1:\d+$/);
  const base=forest+'/dark-forest/';
  stage='anonymous';assert.equal((await fetch(base,{redirect:'error'})).status,401);
  assert.equal((await fetch(canvas+'/api/df-m9/roots')).status,403);
  assert.equal((await fetch(canvas+'/api/df-m9/login-token')).status,401);
  stage='chromium';
  browser=await chromium.launch({headless:true,args:['--disable-background-networking','--no-proxy-server',
    '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1','--ignore-certificate-errors-spki-list='+pin,
    '--use-gl=angle','--use-angle=swiftshader','--enable-unsafe-swiftshader','--disable-gpu']});
  let outside=0;
  const frames=[[],[]],received=[[],[]];
  async function visit(i) {
    stage='browser-'+i;
    const ctx=await browser.newContext({viewport:{width:1440,height:1800},reducedMotion:'reduce',serviceWorkers:'block'});
    await ctx.route('**/*',r=>{
      if(r.request().url().startsWith(base)||r.request().url().startsWith(canvas+'/'))return r.continue();
      outside++;return r.abort();
    });
    await ctx.addCookies([{name:'df_session',value:users[i].session,domain:'127.0.0.1',path:'/dark-forest/',secure:true,httpOnly:true,sameSite:'Strict'},
      {name:'m9_canvas',value:users[i].ticket,domain:'127.0.0.1',path:'/api/df-m9/login-token',secure:true,httpOnly:true,sameSite:'Strict'}]);
    const page=await ctx.newPage();page.setDefaultTimeout(12000);
    page.on('response',resp=>{if(resp.status()>=400)diagnostic.forestHttp=resp.status();});
    page.on('websocket',ws=>{
      ws.on('framesent',e=>frames[i].push(JSON.parse(e.payload.toString())));
      ws.on('framereceived',e=>{const x=JSON.parse(e.payload.toString());if(x.type.startsWith('m3.'))received[i].push(x);});
    });
    await df.open(page,base);return page;
  }
  const a=await visit(0),b=await visit(1);
  stage='teammate-choices';assert.equal(await b.locator('[data-action="open-plant"]:visible').count(),0);
  stage='plant';const id=await df.plant(a),bare=id.slice(7);
  const plant=frames[0].find(x=>x.type==='m3.plant'),hello=frames[0].find(x=>x.type==='hello');
  assert(plant&&hello);assert(!frames[0].some(x=>x.type==='command'));
  assert.equal(frames.flat().filter(x=>x.type==='m3.plant').length,1);
  assert(received[0].some(x=>x.type==='m3.result'&&x.phase==='pending'&&x.canvasId===id&&!x.replayed));
  for(const p of [a,b])await df.owner(p,id,'first',1);
  await step('planted',{id:bare});
  stage='select';for(const p of [a,b])await df.select(p,id,canvas);
  await df.denied(b,'release');await df.denied(b,'claim');
  stage='plant-replay';const replay=await wire(a,hello,plant);
  assert(replay.replayed&&replay.canvasId===id&&replay.phase==='confirmed');counts.plantReplay=true;
  stage='plant-denials';
  for(const [p,frame] of [[a,{...plant,commandId:randomUUID(),workspace:'other'}],
      [a,{...plant,commandId:randomUUID(),profile:'other'}],[b,{...plant,commandId:randomUUID()}],
      [b,{v:1,type:'m3.status',commandId:plant.commandId}]]) {
    const refusal=await wire(p,hello,frame);
    assert.deepEqual(refusal,{v:1,type:'m3.rejected',commandId:frame.commandId,code:'unavailable'});
  }
  counts.plantDenials=3;counts.foreignLookupDenied=true;
  async function native(p) {
    stage='native-link';const link=p.locator(`a[href="${canvas}/conversations/${bare}"]:visible`).first();
    const [tab]=await Promise.all([p.context().waitForEvent('page',{timeout:10000}),link.click()]);
    tab.setDefaultTimeout(12000);
    tab.on('pageerror',()=>{diagnostic.clientError=true;});
    tab.on('response',resp=>{if(resp.status()>=400)diagnostic.canvasHttp=resp.status();});
    await tab.waitForURL(canvas+'/conversations/'+bare);return tab;
  }
  const x=await native(a),y=await native(b);
  await mirror(x,'owner',1,false);await mirror(y,'reader',1,false);
  await denials(y,1);await deny(x,'events',null);await deny(x,'pause',1,randomUUID(),{'X-Session-API-Key':'refuse'});
  // Random unwitnessed fixture target. No catalog discovery or other workspace.
  const absent=randomUUID();assert.notEqual(absent,bare);
  await deny(x,'events',1,randomUUID(),{},absent);await deny(x,'run',1,randomUUID(),{},absent);
  counts.otherTargetDenied=2;
  const firstKey=await command(x,'first',1,'events','first-test-message');
  await deny(x,'events',1,firstKey);
  await mirror(y,'reader',1);await y.locator('[data-event-kind="user-message"]').filter({hasText:'first-test-message'}).waitFor();
  await command(x,'first',1,'pause');await command(x,'first',1,'run');await command(x,'first',1,'interrupt');
  await mirror(x,'owner',1);
  // A real original-owner send reaches the SDK, waits immediately before
  // its append authorization, and continues only after B owns the root.
  await step('arm');
  await x.locator('[data-m9-composer]').fill('delayed-must-not-append');
  const pending=x.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/events'),{timeout:40000}).catch(()=>null);
  await button(x,'send').click();await step('wait');
  stage='release-first';await df.act(a,'release');for(const p of [a,b])await df.owner(p,id,'',2);
  await mirror(y,'free',2);await deny(y,'events',2);
  stage='released-replay';const afterRelease=await wire(a,hello,plant);
  assert(afterRelease.replayed&&afterRelease.canvasId===id&&afterRelease.phase==='confirmed');
  await mirror(y,'free',2);counts.replayWhileFree=true;
  stage='claim-second';await df.act(b,'claim');for(const p of [a,b])await df.owner(p,id,'second',3);
  await step('resume');const blocked=await pending;
  assert.equal(blocked?.status(),403);await step('transferred');
  await mirror(x,'reader',3);await mirror(y,'owner',3);
  await denials(x,1);await denials(x,3);await denials(y,1);
  stage='stale-forest';const release=frames[0].find(x=>x.type==='command');assert(release);
  const stale=await wire(a,hello,{...release,commandId:randomUUID()});
  assert.equal(stale.outcome,'conflict');assert.equal(stale.observed.rev??stale.observed.claimRev,'3');counts.staleForest=true;
  await command(y,'second',3,'events','second-test-message');
  stage='reconnect';await df.open(b,base);await df.owner(b,id,'second',3);await y.reload();await mirror(y,'owner',3,false);
  for(const tab of [x,y,a,b])await tab.close();
  await step('restart');
  const aa=await visit(0),bb=await visit(1);
  for(const p of [aa,bb]){await df.owner(p,id,'second',3);await df.select(p,id,canvas);}
  const xx=await native(aa),yy=await native(bb);
  await mirror(xx,'reader',3,false);await mirror(yy,'owner',3,false);
  stage='restart-replay';const again=await wire(aa,hello,plant);assert(again.replayed&&again.canvasId===id&&again.phase==='confirmed');
  await deny(xx,'events',1,firstKey);await deny(yy,'events',3,firstKey);
  await step('arm-pause');
  const pausing=yy.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/pause'),{timeout:40000}).catch(()=>null);
  await button(yy,'pause').click();await step('wait');
  stage='release-second';await df.act(bb,'release');for(const p of [aa,bb])await df.owner(p,id,'',4);
  await mirror(xx,'free',4);
  stage='reclaim-first';await df.act(aa,'claim');for(const p of [aa,bb])await df.owner(p,id,'first',5);
  await step('resume');assert.equal((await pausing)?.status(),403);
  await mirror(xx,'owner',5);await mirror(yy,'reader',5);await denials(xx,1);await denials(yy,3);
  await command(xx,'first',5,'events','reclaimed-test-message');
  await mirror(yy,'reader',5);stage='history';
  for(const tab of [xx,yy]) {
    const rows=tab.locator('[data-event-kind="user-message"]');
    assert.equal(await rows.count(),3);
    for(const text of ['first-test-message','second-test-message','reclaimed-test-message'])assert.equal(await rows.filter({hasText:text}).count(),1);
  }
  stage='traffic';diagnostic.outside=outside;assert.equal(outside,0);
  // The UI created one intent; wire() explicitly replayed that exact intent
  // before release, after release and after restart, plus three refusals.
  const plants=frames.flat().filter(x=>x.type==='m3.plant');diagnostic.plantFrames=plants.length;
  assert.equal(plants.length,7);
  assert.deepEqual(plants.filter(x=>x.commandId===plant.commandId),[plant,plant,plant,plant]);counts.duplicatePlantFrames=3;
  assert(!frames.flat().some(x=>x.type.startsWith('m4.')));
  await step('withdraw-run');await mirror(xx,'reader',5);await deny(xx,'run',5);
  await step('withdraw-claim');await denials(xx,5);
  await step('withdraw-session');
  stage='revoked-login';
  const refreshed=xx.waitForResponse(r=>r.url()===canvas+'/api/df-m9/login-token');
  await button(xx,'refresh').click();assert.equal((await refreshed).status(),401);
  await xx.locator('[data-owner-mode="unavailable"]').waitFor();
  assert.equal(await xx.locator('[data-event-id]').count(),0);
  assert.equal(await xx.getByTestId('chat-input').getAttribute('contenteditable'),'false');
  assert.equal((await aa.reload()).status(),401);
  await mirror(yy,'reader',5);counts.sessionWithdrawal=true;counts.missingGrantDenials=5;
  counts.uiPlant=1;counts.persistedMessages=3;counts.claimTransitions=4;counts.restartReplay=true;
  await browser.close();browser=null;tell({op:'done',counts});
} catch(err) {
  const loc=String(err.stack).match(/accept\.mjs:(\d+)/);if(loc)diagnostic.at_browser=Number(loc[1]);
  if(/^M9_[A-Z_]{1,48}$/.test(err.message))stage=err.message.toLowerCase();
  diagnostic.stage=stage;tell({op:'failed',diagnostic:{...counts,...diagnostic}});process.exitCode=1;
} finally {
  if(browser)await browser.close();process.stdin.destroy();
}
