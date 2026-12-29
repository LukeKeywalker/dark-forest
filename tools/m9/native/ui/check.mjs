// Guarded Node 24 synthetic exercise of the actual TypeScript policy + transport.
import {stripTypeScriptTypes} from 'node:module';
import {readFileSync} from 'node:fs';
import assert from 'node:assert/strict';
import {transforms} from './source_patch.mjs';
import {homedir} from 'node:os';
const pkg=homedir()+'/Projects/openhands/.local/runtime/npm/node_modules/@openhands/agent-canvas';
const manifest=JSON.parse(readFileSync(pkg+'/package.json','utf8'));
assert.equal(manifest.name,'@openhands/agent-canvas');
assert.equal(manifest.version,'1.54.0');
for(const [name,apply] of Object.entries(transforms)) {
  const map=JSON.parse(readFileSync(pkg+'/dist/'+name+'.js.map','utf8'));
  const indices=map.sources.flatMap((source,i)=>['ts','tsx'].some(ext=>source.endsWith(`/src/${name}.${ext}`))?[i]:[]);
  assert.equal(indices.length,1);
  const original=map.sourcesContent[indices[0]];
  const patched=apply(original);
  assert.notEqual(patched,original);
  if(map.sources[indices[0]].endsWith('.ts')) stripTypeScriptTypes(patched);
}
for(const name of ['owner-actions','use-owner-state','conversation-owner-store']) {
  stripTypeScriptTypes(readFileSync(new URL(`./patch-v2/src/components/features/conversation-owner/${name}.ts`,import.meta.url),'utf8'));
}
function load(name, parent) {
  const f = new URL(`./patch-v2/src/components/features/conversation-owner/${name}.ts`,import.meta.url);
  let src = stripTypeScriptTypes(readFileSync(f,'utf8'));
  if(parent) src=src.replace('"./owner-mode"',JSON.stringify(parent));
  return 'data:text/javascript;base64,'+Buffer.from(src).toString('base64');
}
const mode=load('owner-mode');
const {parseDfM9OwnerResponse:parse,isStaleCommand}=await import(mode);
const {submitOwnerGatedCommand:submit}=await import(load('owner-command-transport',mode));
const {fetchDfM9OwnerState:get}=await import(load('owner-state-client',mode));
const id=crypto.randomUUID(), other=crypto.randomUUID();
const body={owner_id:'first',conversation_id:id,mode:'owner',revision:1};
const state=await get(async p=>{assert.equal(p,`/api/df-m9/owner/${id}`);return body},id);
assert.equal(state.mode,'owner');
assert.equal(parse({...body,owner_id:null},id),null);
assert.equal(parse({...body,revision:0},id),null);
assert.equal(parse(body,other),null);
assert.equal(await get(async()=>{throw Error()},id),null);
const fresh={fresh:true,state};
for(const rev of [0,2]) assert(isStaleCommand({conversationId:id,claimRev:rev},fresh));
const seen=new Set();
const transport={post:async (path,_,headers)=>{
  assert.equal(headers['X-DF-Claim-Rev'],'1');
  const key=headers['X-DF-Command-Id'];assert(key && !seen.has(key));seen.add(key);
  return {status:200};
}};
for(const op of ['events','pause','interrupt','run']){
  const request={conversationId:id,path:`/api/conversations/${id}/${op}`,body:{}};
  for(const entry of [undefined, {...fresh,fresh:false}, {fresh:true,state:{...state,mode:'reader'}},
    {fresh:true,state:{...state,mode:'free',ownerId:null}}, {fresh:true,state:{...state,conversationId:other}}]){
    assert(!(await submit({transport,getEntry:()=>entry,request})).submitted);
  }
  assert(!(await submit({transport,getEntry:()=>fresh,request:{...request,path:request.path.replace(id,other)}})).submitted);
  assert((await submit({transport,getEntry:()=>fresh,request})).submitted);
}
assert.equal(seen.size,4);
console.log('owner-transport-ok');
