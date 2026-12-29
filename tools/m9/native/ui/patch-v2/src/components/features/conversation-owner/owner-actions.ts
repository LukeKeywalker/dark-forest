// M9-only. The trusted login integration supplies a short-lived individual
// API-scope credential for EACH request. No fallback, cookies or persistence.
import { useConversationOwnerStore as ownerStore } from './conversation-owner-store';
import { submitOwnerGatedCommand } from './owner-command-transport';
import { setDfM9OwnerFetchProvider } from './use-owner-state';

type Issue = () => Promise<string>;
let issue: Issue | null = null;
let generation = 0;

async function call(path: string, method: 'GET' | 'POST', headers: Record<string,string>, body?: unknown) {
  if (!issue || location.protocol !== 'https:' || !navigator.onLine ||
      !/^\/api\/(?:df-m9\/owner\/[0-9a-f-]{36}|conversations\/[0-9a-f-]{36}\/(?:events|pause|interrupt|run))$/.test(path)) {
    throw new Error('Individual Canvas authority unavailable');
  }
  const session = generation;
  const jwt = await issue();
  if (session !== generation || !/^[\w-]+\.[\w-]+\.[\w-]+$/.test(jwt)) throw new Error('Login changed');
  const response = await fetch(path, { method, mode: 'same-origin', credentials: 'omit',
    redirect: 'error', cache: 'no-store', referrerPolicy: 'no-referrer',
    signal: AbortSignal.timeout(10000),
    headers: {...headers, Authorization: `Bearer ${jwt}`, 'Content-Type': 'application/json'},
    body: method === 'POST' ? JSON.stringify(body) : undefined });
  if (!response.ok || session !== generation) throw new Error('Canvas command not confirmed');
  return response;
}

export function setIndividualLogin(provider: Issue | null) {
  generation += 1;
  issue = provider;
  ownerStore.getState().reset();
  setDfM9OwnerFetchProvider(provider ? async path => (await call(path,'GET',{})).json() : null);
  window.dispatchEvent(new Event('df-m9-auth-change'));
}

export async function ownerAction(id: string, op: 'events' | 'pause' | 'interrupt' | 'run', body: unknown = {}) {
  const getEntry = () => ownerStore.getState().mirrorsByConversation[id];
  const entry = getEntry();
  if (!issue || !entry?.fresh || entry.state?.mode !== 'owner') throw new Error('Read only');
  try {
    const result = await submitOwnerGatedCommand({
      getEntry, request: {conversationId:id, path:`/api/conversations/${id}/${op}`,body},
      transport: {post: (path, data, headers) => call(path,'POST',headers,data)},
    });
    if (!result.submitted) throw new Error('Canvas command not confirmed; inspect status before retrying');
    return {success:true};
  } finally {
    // Never hold onto a permission snapshot after a command or transport gap.
    if (getEntry() === entry) ownerStore.getState().markUnavailable(id);
    window.dispatchEvent(new Event('df-m9-refresh'));
  }
}
