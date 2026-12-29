// M9Scenario foreground child. No external requests, logging, screenshots or
// persisted browser profiles. The only output is a closed diagnostic stage.
import http from 'node:http';
import {execFileSync} from 'node:child_process';
import { chromium } from 'playwright';
import assert from 'node:assert/strict';
let stage = 'input', browser, proxy;
try {
  const chunks = [];
  for await (const chunk of process.stdin) chunks.push(chunk);
  const { port, tokens, ingest, child, scope } = JSON.parse(Buffer.concat(chunks).toString());
  assert(Number.isInteger(port) && port > 0 && port < 65536 && new Set(tokens).size === 3 && !tokens.includes(ingest));
  const upstream = (req) => {
    const headers = { ...req.headers, host: 'forest.invalid' };
    if (headers.origin) headers.origin = 'https://forest.invalid';
    return { hostname:'127.0.0.1', port, path:req.url, method:req.method, headers, agent:false };
  };
  proxy = http.createServer((req,res) => {
    const outgoing = http.request(upstream(req), r => { res.writeHead(r.statusCode,r.headers); r.pipe(res); });
    outgoing.on('error', () => res.destroy());
    req.pipe(outgoing);
  });
  proxy.on('upgrade',(req,socket,head) => {
    const outgoing = http.request(upstream(req));
    outgoing.on('upgrade',(resp,other,rest) => {
      socket.write('HTTP/1.1 101 Switching Protocols\r\n' + Object.entries(resp.headers).map(([k,v])=>`${k}: ${v}\r\n`).join('')+'\r\n');
      if (rest.length) socket.write(rest);
      if (head.length) other.write(head);
      socket.on('error',()=>other.destroy()).on('close',()=>other.destroy());
      other.on('error',()=>socket.destroy()).on('close',()=>socket.destroy());
      socket.pipe(other).pipe(socket);
    });
    outgoing.on('error',()=>socket.destroy()).on('response',()=>socket.destroy()).end();
  });
  await new Promise(resolve=>proxy.listen(0,'127.0.0.1',resolve));
  const base = `http://127.0.0.1:${proxy.address().port}/dark-forest/`;
  stage='anonymous';
  assert.equal((await fetch(base,{redirect:'error'})).status,401);
  assert.equal((await fetch(base,{headers:{cookie:`df_session=${tokens[0]}; df_session=${tokens[1]}`}})).status,401);
  stage='launch';
  browser = await chromium.launch({headless:true,args:['--use-gl=angle','--use-angle=swiftshader','--enable-unsafe-swiftshader','--disable-gpu']});
  let mutations = 0, m4 = 0;
  async function tab(token) {
    const context = await browser.newContext({viewport:{width:1440,height:1800},reducedMotion:'reduce'});
    await context.route('**/*',r=>r.request().url().startsWith(base) ? r.continue() : r.abort());
    await context.addCookies([{name:'df_session',value:token,url:base,httpOnly:true,sameSite:'Strict'}]);
    const page = await context.newPage();
    page.setDefaultTimeout(15000);
    page.on('websocket', ws=>ws.on('framesent', f=>{
      const x = JSON.parse(f.payload.toString());
      if (x.type === 'm3.plant') mutations++;
      if (x.type.startsWith('m4.')) m4++;
    }));
    stage='bootstrap';
    await page.goto(base);
    await page.waitForSelector('#dark-forest-root[data-m9-plant="true"][data-canvas-origin="https://canvas.invalid"]:not([data-readonly])');
    stage='connected';
    await page.waitForSelector('[data-connection="connected"]');
    assert.equal(await page.locator('.df-demo-picker').count(),0);
    stage='list';
    await page.locator('button[data-action="list-view"]').click();
    return page;
  }
  const a=await tab(tokens[0]), b=await tab(tokens[1]), r=await tab(tokens[2]);
  stage='reader';
  assert.equal(await r.locator('[data-action="open-plant"]:visible,[data-action="plant-submit"]:visible').count(),0);
  stage='open';
  await a.locator('button[data-action="open-plant"]').click();
  stage='choice';
  const ws=a.locator('[data-m3-workspace-option="mirror"]');
  await ws.waitFor();
  if ((await ws.getAttribute('data-selected')) !== 'true') await ws.click();
  const profile=a.locator('[data-m3-profile-option="studio"]');
  await profile.waitFor();
  if ((await profile.getAttribute('data-selected')) !== 'true') await profile.click();
  stage='plant';
  await a.locator('[data-action="plant-submit"]').click();
  stage='confirmed';
  await a.waitForSelector('[data-m3-state="confirmed"]',{state:'attached'});
  const id=await a.locator('[data-m3-conversation-id]').first().getAttribute('data-m3-conversation-id');
  assert.match(id,/^canvas:[0-9a-f-]{36}$/);
  for (const [index,page] of [a,b,r].entries()) {
    stage='visibility';
    const row=page.locator(`[data-m2-id="${id}"]:visible`).first();
    await row.waitFor();
    await row.click();
    stage='link';
    await page.waitForSelector(`a[href="https://canvas.invalid/conversations/${id.slice(7)}"]`);
    stage='ownership';
    await page.waitForSelector('[data-claim-rev="1"]',{state:'attached'});
    await page.waitForSelector('[data-claim-owner="first"]',{state:'attached'});
    if(index) assert.equal(await page.locator('button[data-action="release"]:visible:enabled').count(),0);
  }
  stage='feed';
  const events=execFileSync('python3',['-B','-m','tools.m9.feed.fixture'],{
    input:JSON.stringify([id.slice(7),child,scope]),stdio:['pipe','pipe','ignore'],timeout:10000});
  assert.equal(JSON.parse(events).length,6);
  for(const name of ['ingest','duplicate']) {
    stage=name;
    const delivery=await fetch(base+'ingest',{method:'POST',headers:{Authorization:'Bearer '+ingest,
      'Content-Type':'application/json'},body:events});
    assert.equal(delivery.status,204);
  }
  stage='nested';
  const nested=b.locator(`[data-m2-id="canvas:${child}"]:visible`).first();
  await nested.waitFor();
  await nested.click();
  await b.waitForSelector(`a[href="https://canvas.invalid/conversations/${child}"]`);
  stage='metadata-denial';
  const bad = await fetch(base+'ingest',{method:'POST',headers:{Authorization:'Bearer '+ingest,'Content-Type':'application/json'},
    body:JSON.stringify([{id:'bad-workspace',node:id,t:123456,kind:'metadata',data:{workspace:'/synthetic/other'}}])});
  assert.notEqual(bad.status,204);
  stage='reconnect';
  await a.reload();
  await a.waitForSelector('[data-connection="connected"]');
  await a.waitForSelector('[data-claim-owner="first"]',{state:'attached'});
  assert.equal(mutations,1); assert.equal(m4,0);
  stage='complete';
} catch { process.exitCode = 1; }
finally {
  if (browser) await browser.close();
  if (proxy) { proxy.closeAllConnections(); proxy.close(); }
  console.log(stage);
}
