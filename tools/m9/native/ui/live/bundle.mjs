// Guarded, offline Agent Canvas 1.54.0 conversation build. Use the genuine
// TS sources for modules with tree-shaken providers and for protected edits;
// the type guards are the shipped JS. Never write into a dependency tree.
import {readFileSync, writeFileSync, mkdirSync, realpathSync} from 'node:fs';
import {dirname, join, resolve} from 'node:path';
import {fileURLToPath,pathToFileURL} from 'node:url';
import assert from 'node:assert/strict';
import {transforms} from '../source_patch.mjs';
const here=dirname(fileURLToPath(import.meta.url));
const root=resolve(here,'../../../../..');
const out=resolve(process.argv[2]);
assert.equal(out,join(process.cwd(),'client'));
assert.equal(realpathSync(process.cwd()),process.cwd());
assert.equal(dirname(dirname(process.cwd())),join(root,'target/verification'));
assert.match(process.cwd().slice(join(root,'target/verification').length),/^\/m4-M9-isolated-[\w.-]+\/test-[\w-]+$/);
const modules=join(process.env.M9_RUNTIME,'npm/node_modules');
const pkg=join(modules,'@openhands/agent-canvas');
const read=p=>readFileSync(p,'utf8');
const manifest=JSON.parse(read(join(pkg,'package.json')));
assert.equal(manifest.name,'@openhands/agent-canvas');
assert.equal(manifest.version,'1.54.0');
const dist=join(pkg,'dist');
const src=join(out,'src');
mkdirSync(out,{mode:0o700});
function stage(name,content) {
  const path=join(src,name);
  mkdirSync(dirname(path),{recursive:true});
  writeFileSync(path,content,{flag:'wx'});
}
function source(name,ext) {
  const map=JSON.parse(read(join(dist,name+'.js.map')));
  const matches=map.sources.map((v,i)=>v.endsWith(`/src/${name}.${ext}`)?i:-1).filter(i=>i>=0);
  assert.equal(matches.length,1);
  const content=map.sourcesContent[matches[0]];
  assert.equal(typeof content,'string');
  return content;
}
for(const name of ['hooks/use-send-message','hooks/mutation/conversation-mutation-utils']) {
  const body=transforms[name](source(name,'ts'));
  assert.match(body,/ownerAction/);
  assert.doesNotMatch(body,/useConversationWebSocket|fetchConversationData|ConversationClient|AgentServerConversationService|pauseCloudSandbox/);
  stage(name+'.ts',body);
}
for(const [name,apply] of Object.entries(transforms)) {
  if(name.startsWith('components/features/chat/'))stage(name+'.tsx',apply(source(name,'tsx')));
}
for(const name of ['components/features/chat/utils/chat-input.utils','stores/conversation-store',
    'utils/conversation-local-storage','components/features/conversation/conversation-overview-sections','i18n/declaration']) {
  stage(name+'.ts',source(name,'ts'));
}
// Pull just the genuine class-name helper; the remainder of this barrel
// imports the entire cloud status/transport tree, not used on this surface.
const utils=source('utils/utils','ts');
const imports=utils.slice(0,utils.indexOf('import { Provider }'));
const cn=utils.match(/const mergeTailwindClasses = [\s\S]*?export function cn\([\s\S]*?\n\}/);
assert(cn && imports.includes('tailwind-merge') && imports.includes('clsx'));
stage('utils/utils.ts',imports+cn[0]);
stage('context/navigation-context.tsx',source('context/navigation-context','tsx'));
stage('hooks/use-conversation-id.ts',source('hooks/use-conversation-id','ts'));
const owner='components/features/conversation-owner';
for(const name of ['conversation-owner-store','owner-state-client','owner-mode','owner-actions','owner-command-transport','use-owner-state']) {
  stage(`${owner}/${name}.ts`,read(join(here,'../patch-v2/src',owner,name+'.ts')));
}
stage(`${owner}/owner-session.ts`,read(join(here,'src/owner-session.ts')));
for(const name of ['isolated-client.tsx','isolated-api.ts']) stage(name,read(join(here,name)));
const {build}=await import(pathToFileURL(join(modules,'vite/dist/node/index.js')).href);
await build({configFile:false,envFile:false,root:src,cacheDir:join(out,'cache'),publicDir:false,
  define:{'process.env.NODE_ENV':'"production"'},
  resolve:{alias:[
    {find:'#/types/agent-server/type-guards',replacement:join(dist,'types/agent-server/type-guards.js')},
    ...['pause','play-solid'].map(icon=>({find:`#/icons/${icon}.svg?react`,replacement:join(dist,`icons/${icon}.svg.js`)})),
    {find:'#',replacement:src},
    ...['react','react-dom','zustand','clsx','tailwind-merge','i18next','react-i18next','lucide-react']
      .map(find=>({find,replacement:join(modules,find)})),
  ]},
  build:{outDir:out,emptyOutDir:false,copyPublicDir:false,minify:true,reportCompressedSize:false,
    rollupOptions:{input:join(src,'isolated-client.tsx'),output:{format:'iife',entryFileNames:'client.js',inlineDynamicImports:true}}},
  logLevel:'error'});
assert.match(read(join(out,'client.js')),/data-m9-root/);
