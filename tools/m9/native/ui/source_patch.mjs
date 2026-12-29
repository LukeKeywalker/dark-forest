// Pure M9 Agent Canvas 1.54.0 overlay. Inputs are matching source strings;
// no source-map extraction on disk, installation or deployment. Add the
// patch-v2/src modules in the non-live build before using these edits.
function once(src, before, after) {
  const parts=src.split(before);
  if(parts.length!==2) throw Error('unsupported source');
  return parts[0]+after+parts[1];
}
const base='#/components/features/conversation-owner';
const action=`import { ownerAction } from "${base}/owner-actions";\n`;
function send(src) {
  let s=once(src,'import { useConversationWebSocket } from "#/contexts/conversation-websocket-context";',action);
  s=once(s,'  const conversationContext = useConversationWebSocket();','');
  s=once(s,'      if (conversationContext) {','      if (conversationId) {');
  s=once(s,'        if (action === "message" && args?.content) {',`        if (args?.file_urls?.length) throw new Error('Unsupported file delivery');
        if (action === "message" && args?.content) {`);
  s=once(s,`          // Send via WebSocket context (uses correct host/port)
          const result = await conversationContext.sendMessage({
            role: "user",
            content,
          });
          return result;`,`          await ownerAction(conversationId, 'events', {role:'user', content, run:true});
          return {queued:false};`);
  return once(s,'    [conversationContext, conversationId],','    [conversationId],');
}
function controls(src) {
  const first=src.indexOf('export const interruptConversation =');
  const end=src.indexOf('export const patchConversationInCache =');
  if(first<=0 || end<=first) throw Error('unsupported control hooks');
  // The unguarded SDK/cloud mutations are deliberately not carried over.
  const helpers=src.slice(first,end);
  const required=['interruptConversation','pauseConversation','resumeConversation','askAgent',
                  'startGoal','stopGoal','resumeGoal','updateConversationSecrets'];
  const names=[...helpers.matchAll(/export const (\w+) =/g)].map(m=>m[1]);
  if(names.length!==required.length || required.some(n=>!names.includes(n))) throw Error('unknown control');
  return action+`import type { QueryClient } from '@tanstack/react-query';
import type { AppConversation } from '#/api/conversation-service/agent-server-conversation-service.types';
type ExecutionStatusValue = AppConversation['execution_status'];
export const interruptConversation = (id:string) => ownerAction(id,'interrupt');
export const pauseConversation = (id:string) => ownerAction(id,'pause');
export const resumeConversation = (id:string) => ownerAction(id,'run');
const unsupported = async (..._args:unknown[]):Promise<never> => { throw new Error('Not available on this server'); };
export const askAgent=unsupported, startGoal=unsupported, stopGoal=unsupported, resumeGoal=unsupported, updateConversationSecrets=unsupported;
`+src.slice(end);
}
function status(src) {
  let s=`import { useConversationOwnerStore } from "${base}/conversation-owner-store";\n`+src;
  s=once(s,'  const isMenuVisible = menuOpen || hoveredOpen;',`  const writable = useConversationOwnerStore(s => {
    const e = conversationId && s.mirrorsByConversation[conversationId];
    return !!e && e.fresh && e.state?.mode === 'owner';
  });
  const isMenuVisible = writable && (menuOpen || hoveredOpen);`);
  return once(s,'            aria-expanded={isMenuVisible}',`            disabled={!writable}
            aria-expanded={isMenuVisible}`);
}
function noRetry(src) {
  return once(src,'    mutationKey:',`    retry: false,
    networkMode: 'always', // fail if offline, never resume an old queued action
    mutationKey:`);
}
// Use the original native field and buttons, including their key handling,
// accessibility and callbacks. Owner state can only narrow existing gates.
function chatControl(testId,action) {
  return src=>{
    let s=`import { useOwnerWritable } from "${base}/use-owner-state";\n`+src;
    if(action==='pause') {
      s=once(s,'  handleStop: () => void;', '  handleStop: () => void;\n  disabled?: boolean;');
      s=once(s,'{ handleStop }: ChatStopButtonProps','{ handleStop, disabled = false }: ChatStopButtonProps');
      s=once(s,'      onClick={handleStop}', '      disabled={disabled}\n      onClick={handleStop}');
    }
    s=once(s,'  const { t } = useTranslation("openhands");',`  const { t } = useTranslation("openhands");
  const writable = useOwnerWritable();
  disabled = disabled || !writable;`);
    const test=`data-testid="${testId}"`;
    return once(s,test, test+(action==='composer'?' data-m9-composer':` data-action="${action}"`));
  };
}
export const transforms = {
  'components/features/chat/components/chat-input-field':chatControl('chat-input','composer'),
  'components/features/chat/chat-send-button':chatControl('submit-button','send'),
  'components/features/chat/chat-stop-button':chatControl('stop-button','pause'),
  'components/features/chat/chat-play-button':chatControl('play-button','run'),
  'hooks/use-send-message':send,
  'hooks/mutation/conversation-mutation-utils':controls,
  'hooks/mutation/use-unified-start-conversation':noRetry,
  'hooks/mutation/use-unified-stop-conversation':noRetry,
  'components/features/conversation/conversation-name-with-status':status,
  'wrapper/event-handler':src=>`import { useOwnerState } from "${base}/use-owner-state";\n`+
    once(src,'  useHandleWSEvents();',`  useOwnerState();
  useHandleWSEvents();`),
};
