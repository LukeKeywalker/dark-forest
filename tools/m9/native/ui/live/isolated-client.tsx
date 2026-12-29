/**
 * M9 isolated native client — entry (lane m9-native-ui).
 *
 * NEW file. Bundled by live/bundle.mjs into OUTPUTDIR/client.js (IIFE).
 * Served by the coordinator on https localhost at /conversations/{uuid};
 * this entry mounts into div#root (created if the host has not mounted it).
 *
 * Everything user-facing below is genuine Agent Canvas 1.54.0 code or real
 * isolated-instance data — no mocks, no fabricated rows, no legacy SDK
 * websockets, no runtime external requests:
 *
 *  - REAL use-send-message hook (Astra source_patch transform: routes
 *    through owner-actions -> POST /api/conversations/{uuid}/events with
 *    X-DF-Claim-Rev / X-DF-Command-Id).
 *  - REAL conversation mutation utils (Astra transform: pause/interrupt/run
 *    -> owner-actions command paths).
 *  - REAL NavigationProvider + use-conversation-id from the installed dist
 *    (the hook reads conversationId from the genuine navigation context, so
 *    the real URL /conversations/{uuid} drives the real hook).
 *  - REAL type-guards from the installed dist for event classification.
 *  - REAL owner-state stack (patch-v2 modules): fresh authenticated
 *    GET /api/df-m9/owner/{uuid}, fail-closed gating, DarkForest
 *    release/reclaim guidance.
 *
 * The native chat input, send/stop/play buttons, store and input utilities
 * are built from the shipped sources. A small route shell replaces the
 * cloud dashboard and renders native events without any external resources.
 */
import React from "react";
import { createRoot } from "react-dom/client";
import i18n from 'i18next';
import { initReactI18next } from 'react-i18next';
import { ChatInputField } from '#/components/features/chat/components/chat-input-field';
import { ChatSendButton } from '#/components/features/chat/chat-send-button';
import { ChatStopButton } from '#/components/features/chat/chat-stop-button';
import { ChatResumeAgentButton } from '#/components/features/chat/chat-play-button';
import { clearTextContent, getTextContent, insertTextAtCaret } from '#/components/features/chat/utils/chat-input.utils';
import { NavigationProvider } from "#/context/navigation-context";
import {
  isMessageEvent,
  isUserMessageEvent,
  isObservationEvent,
  isActionEvent,
} from "#/types/agent-server/type-guards";
// Staged genuine modules (Astra-transformed originals, see bundle.mjs).
import { useSendMessage } from "./hooks/use-send-message";
import {
  pauseConversation,
  interruptConversation,
  resumeConversation,
} from "./hooks/mutation/conversation-mutation-utils";
// M9 owner stack (patch-v2 + live additions).
import { useOwnerState } from "./components/features/conversation-owner/use-owner-state";
import { useConversationOwnerStore } from "./components/features/conversation-owner/conversation-owner-store";
import { ownerActionGuidance } from "./components/features/conversation-owner/owner-mode";
import {
  startOwnerSession,
  stopOwnerSession,
} from "./components/features/conversation-owner/owner-session";
// Isolated-instance API reads (bearer, credentials omit — df_native.py).
import { setTokenIssuer, fetchConversation, searchEvents } from "./isolated-api";

// Local resources only. Do not initialize any cloud locale/telemetry plugin.
void i18n.use(initReactI18next).init({lng:'en', fallbackLng:false, initImmediate:false,
  resources:{en:{openhands:{'CHAT_INTERFACE$TOOLTIP_SEND_MESSAGE':'Send message',
    'BUTTON$STOP':'Pause','AGENT$RESUME_TASK':'Resume','SUGGESTIONS$WHAT_TO_BUILD':'Message',
    'COMMON$LET_S_WORK_ON_A_PLAN':'Message'}}}});

const CONVERSATION_PATH =
  /^\/conversations\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\/?$/i;

function conversationIdFromLocation(): string | null {
  const match = CONVERSATION_PATH.exec(window.location.pathname);
  return match ? match[1].toLowerCase() : null;
}

/** Text of a genuine MessageEvent (llm_message content, text parts only). */
function eventText(event: unknown): string {
  const message = (event as { llm_message?: { content?: unknown } })?.llm_message;
  const content = Array.isArray(message?.content) ? message.content : [];
  return content
    .filter(
      (part): part is { type: "text"; text: string } =>
        !!part &&
        typeof part === "object" &&
        (part as { type?: unknown }).type === "text" &&
        typeof (part as { text?: unknown }).text === "string",
    )
    .map((part) => part.text)
    .join("\n");
}

function eventKind(event: unknown): string {
  if (isMessageEvent(event)) return isUserMessageEvent(event) ? "user-message" : "agent-message";
  if (isObservationEvent(event)) return "observation";
  if (isActionEvent(event)) return "action";
  return "other";
}

interface ConversationViewProps {
  conversationId: string;
}

function ConversationView({ conversationId }: ConversationViewProps) {
  // Genuine hook (Astra-transformed): owner-gated send through owner-actions.
  const { send } = useSendMessage();
  // Genuine owner state: fresh authenticated lookup, fail-closed gating.
  const owner = useOwnerState();
  const mirror = useConversationOwnerStore((state) =>
    state.mirrorsByConversation[conversationId],
  );

  const input = React.useRef<HTMLDivElement>(null);
  const [draft, setDraft] = React.useState("");
  const [conversation, setConversation] = React.useState<Record<string, unknown> | null>(null);
  const [events, setEvents] = React.useState<unknown[]>([]);
  const [error, setError] = React.useState<string | null>(null);
  const [busy, setBusy] = React.useState(false);

  const reload = React.useCallback(async () => {
    const [conversationBody, eventPage] = await Promise.all([
      fetchConversation(conversationId),
      searchEvents(conversationId),
    ]);
    setConversation(
      conversationBody && typeof conversationBody === "object"
        ? (conversationBody as Record<string, unknown>)
        : null,
    );
    setEvents(Array.isArray(eventPage) ? eventPage : []);
  }, [conversationId]);

  // Bootstrap the trusted per-user session: login-token (cookie-authenticated,
  // same-origin credentials include) feeds BOTH the owner stack (via
  // startOwnerSession -> setIndividualLogin, per-request bearer, credentials
  // omit) and the isolated read path. Fail closed on any error.
  React.useEffect(() => {
    let active = true;
    (async () => {
      try {
        const issue = async (): Promise<string> => {
          const response = await fetch("/api/df-m9/login-token", {
            method: "GET",
            credentials: "include",
            cache: "no-store",
            redirect: "error",
          });
          if (!response.ok) throw new Error("login-token unavailable");
          const body = (await response.json()) as { token?: unknown };
          if (!body || typeof body.token !== "string" || !body.token) {
            throw new Error("login-token malformed");
          }
          return body.token;
        };
        setTokenIssuer(issue);
        startOwnerSession(issue);
        if (!active) return;
        await reload();
      } catch (bootstrapError) {
        if (active) {
          setError(bootstrapError instanceof Error ? bootstrapError.message : String(bootstrapError));
        }
      }
    })();
    return () => {
      active = false;
      setTokenIssuer(null);
      stopOwnerSession();
    };
  }, [reload]);

  const mode = owner.mode; // "owner" | "reader" | "free" | null (fail closed)
  const isOwner = mode === "owner";
  const guidance = ownerActionGuidance(mode);
  const claimRev = mirror?.fresh ? (mirror.state?.revision ?? null) : null;
  const executionStatus =
    mode !== null && typeof conversation?.execution_status === "string"
      ? conversation.execution_status
      : null;

  const runCommand = async (action: "pause" | "interrupt" | "run") => {
    setBusy(true);
    setError(null);
    try {
      // Genuine Astra-transformed mutation utils -> owner-actions commands.
      if (action === "pause") await pauseConversation(conversationId);
      else if (action === "interrupt") await interruptConversation(conversationId);
      else await resumeConversation(conversationId);
      await reload();
    } catch (commandError) {
      setError(commandError instanceof Error ? commandError.message : String(commandError));
    } finally {
      setBusy(false);
    }
  };

  const onSend = async () => {
    const text = draft.trim();
    if (!text || busy) return;
    setBusy(true);
    setError(null);
    try {
      // Genuine use-send-message hook (owner-gated, single attempt, no replay).
      const result = await send({ action: "message", args: { content: text } });
      if (!result.queued) { clearTextContent(input.current); setDraft(""); }
      await reload();
    } catch (sendError) {
      setError(sendError instanceof Error ? sendError.message : String(sendError));
    } finally {
      setBusy(false);
    }
  };

  const onRefresh = async () => {
    setBusy(true);
    setError(null);
    try {
      await owner.refresh();
      await reload();
    } catch (refreshError) {
      setError(refreshError instanceof Error ? refreshError.message : String(refreshError));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div
      data-m9-root
      data-owner-mode={mode ?? "unavailable"}
      data-claim-rev={claimRev === null ? "" : String(claimRev)}
      style={{ display: "flex", flexDirection: "column", gap: "0.75rem", fontFamily: "monospace", padding: "1rem" }}
    >
      <header data-m9-header style={{ display: "flex", gap: "0.75rem", alignItems: "center", flexWrap: "wrap" }}>
        <span data-m9-conversation-id>{conversationId}</span>
        <span data-m9-execution-status>{executionStatus ?? "unknown"}</span>
        <span data-m9-owner>{mirror?.fresh ? (mirror.state?.ownerId ?? 'Unclaimed') : 'Checking owner'} · {claimRev ?? '—'}</span>
        <span data-m9-readonly-indicator>
          {isOwner ? "owner" : `read-only (${mode ?? "unavailable"})`}
        </span>
        <button type="button" data-action="refresh" disabled={busy} onClick={() => void onRefresh()}>
          Refresh
        </button>
      </header>

      {guidance !== null && (
        <p data-m9-readonly-guidance role="status">{guidance}</p>
      )}
      {error !== null && <p data-m9-error role="alert">{error}</p>}

      <div style={{border:'1px solid #878787',padding:'1rem',borderRadius:'8px'}}>
        <ChatInputField chatInputRef={input} disabled={!isOwner || busy} placeholder="Message"
          onInput={() => setDraft(getTextContent(input.current))}
          onPaste={(e) => {
            e.preventDefault();
            if (isOwner && !busy) insertTextAtCaret(input.current, e.clipboardData.getData('text/plain'));
          }}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
              e.preventDefault(); if (isOwner && !busy) void onSend();
            }
          }}/>
      </div>
      <div data-m9-controls style={{ display: 'flex', gap: '0.5rem', flexWrap: 'wrap' }}>
        <ChatSendButton buttonClassName="" handleSubmit={() => void onSend()} isPending={busy}
          disabled={!isOwner || busy || !draft.trim()} />
        <ChatStopButton disabled={!isOwner || busy} handleStop={() => void runCommand('pause')} />
        <button type="button" data-action="interrupt" disabled={!isOwner || busy} onClick={() => void runCommand('interrupt')}>
          Interrupt
        </button>
        <ChatResumeAgentButton disabled={!isOwner || busy} onAgentResumed={() => void runCommand('run')} />
      </div>

      <ol data-m9-events style={{ listStyle: "none", padding: 0, margin: 0, display: "flex", flexDirection: "column", gap: "0.5rem" }}>
        {mode !== null && events.map((event, index) => {
          const kind = eventKind(event);
          const text = kind === "user-message" || kind === "agent-message" ? eventText(event) : "";
          const id = typeof (event as { id?: unknown })?.id === "string" ? (event as { id: string }).id : String(index);
          const timestamp = typeof (event as { timestamp?: unknown })?.timestamp === "string" ? (event as { timestamp: string }).timestamp : "";
          return (
            <li key={id} data-event-kind={kind} data-event-id={id}>
              <span data-event-timestamp>{timestamp}</span>{" "}
              <span data-event-kind-label>{kind}</span>
              {text !== "" && <pre data-event-text style={{ whiteSpace: "pre-wrap", margin: "0.25rem 0 0" }}>{text}</pre>}
            </li>
          );
        })}
      </ol>
    </div>
  );
}

function App() {
  const conversationId = conversationIdFromLocation();
  if (conversationId === null) {
    return (
      <div data-m9-root data-owner-mode="unavailable" data-claim-rev="" style={{ fontFamily: "monospace", padding: "1rem" }}>
        <p data-m9-error role="alert">Not a conversation route: expected /conversations/&#123;uuid&#125;</p>
      </div>
    );
  }
  // Genuine navigation context: the real use-conversation-id hook (used by
  // the real use-send-message hook) reads conversationId from here, so the
  // real URL drives the real hook.
  const navigationValue = React.useMemo(
    () => ({
      currentPath: window.location.pathname,
      conversationId,
      isNavigating: false,
      navigate: (to: string) => {
        window.history.pushState(null, "", to);
        window.dispatchEvent(new PopStateEvent("popstate"));
      },
    }),
    [conversationId],
  );
  return (
    <NavigationProvider value={navigationValue}>
      <ConversationView conversationId={conversationId} />
    </NavigationProvider>
  );
}

function mount() {
  let root = document.getElementById("root");
  if (!root) {
    // The host normally mounts div#root; create it only if absent.
    root = document.createElement("div");
    root.id = "root";
    document.body.appendChild(root);
  }
  createRoot(root).render(<App />);
}

if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", mount);
} else {
  mount();
}
