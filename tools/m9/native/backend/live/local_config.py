"""Genuine non-shared Agent Server config + genuine profile provisioning
for the isolated M9 acceptance server.

Owns ONLY this file. Everything else (overlay imports, py3.12 env, PG, JWT
generation, TLS, loopback binding, UI build, drivers) belongs to the
coordinator. No server is started here; no credentials are produced,
stored or read; no inference is ever called by this module.

Two entrypoints:

``make_config(state, workspace, public_key, port, model_url) -> Config``
    A genuine ``openhands.agent_server.config.Config`` with:
    * NO shared session key (``session_api_keys=[]`` and
      ``session_api_key_hashes=[]`` — the server is unsecured by NOBODY;
      with no keys configured at all, ``auth.authenticate`` can only ever
      yield the JWT path or anonymous, and the M9 boundary denies
      anonymous);
    * api-scope JWT authentication with the supplied PEM public key
      (``auth_public_keys``; kid/iss/aud constants below — the coordinator's
      JWT issuer must match them and carry scope ``api``);
    * loopback-only posture: ``auth_disabled=False``, no CORS origins,
      ``trust_forwarded_headers=False``. Genuine ``__main__`` binds
      127.0.0.1 by default whenever any credential is configured; the
      coordinator must launch on 127.0.0.1 (the port argument is validated
      here but Config has NO host/port field — binding is the launcher's
      job);
    * ALL state under ``state``: conversations, bash events and worktrees
      live beneath it. (Profiles/secrets land under ``OH_PERSISTENCE_DIR``
      — the coordinator MUST set it beneath ``state`` before startup;
      otherwise genuine ``ServerStores`` would use ``~/.openhands``);
    * no telemetry (exporter ``none``), no webhooks, no marketplaces, no
      VSCode/browser surface, no docker runtime, non-selectable runtime
      (required by ``df_native.install``), single-instance leasing off;
    * ``secret_key=None``: no credential of any kind; sensitive values are
      redacted, which is acceptable for an isolated test server holding no
      secrets (the provisioned LLM profile carries none).

``async provision_profile(app, workspace, model_url) -> str``
    Called DURING lifespan (after the app/context exists). Provisions the
    genuine profiles through the app's OWN ``ServerStores`` (so they land
    under the same ``OH_PERSISTENCE_DIR``):
    * an LLM profile (genuine ``openhands.sdk.llm.llm.LLM``) bound to the
      coordinator-supplied ``model_url`` with NO api key — the coordinator's
      isolated loopback OpenAI-compatible endpoint answers deterministically;
    * an agent profile (genuine ``OpenHandsAgentProfile``,
      ``agent="CodeActAgent"``, the supported built-in non-ACP agent) with
      an explicitly BARE tool set (``tools=[]``), no MCP servers, no
      secrets, no integrations, and a harmless persona. It accepts direct
      writes (message events) and real controls (pause/interrupt/run); a
      ``run`` performs one agent step against ``model_url`` and nothing
      else — this module never triggers it.
    * Returns the profile's stable UUID string. The id is deterministic
      (UUIDv5 of name+workspace+model_url) so re-provisioning the same
      inputs yields the same id; the coordinator seeds ``m9.profiles``
      with it.

Workspace binding note: a genuine ``OpenHandsAgentProfile`` cannot pin a
local working directory (``ProfileSandboxSettings`` is sandbox-spec only);
the LocalWorkspace binding happens at CREATION time — ``df_creation.plant``
already passes ``workspace={"kind": "LocalWorkspace", "working_dir": path}``
in ``StartConversationRequest``. ``provision_profile`` validates and
creates the workspace directory so that creation target exists.

Critical df_creation.py observations (reported, not edited here):
1. ``plant`` builds ``StartConversationRequest`` with ``autotitle``,
   ``tags`` (lowercase ``forestroot`` — valid) and ``agent_profile_id``;
   all fields are genuine. It must pass the profile id that
   ``provision_profile`` returned (seeded into ``m9.profiles.profile_id``).
2. ``witness`` compares ``info.workspace.working_dir == path`` exactly;
   keep ``m9.reservations.workspace`` byte-identical to the creation
   request's ``working_dir`` (no symlink/abspath normalization on either
   side) or the witness fails closed.
3. ``plant``'s two-transaction commit-before-SDK pattern is sound for the
   single-use fence; no change needed for isolated acceptance.
"""
from __future__ import annotations

import pathlib
import re
import uuid
from urllib.parse import urlparse

from openhands.agent_server.config import Config, TelemetrySpec
from openhands.agent_server.jwt_auth import API_SCOPE, AuthPublicKey
from openhands.agent_server.server_context import server_context_of
from openhands.sdk.llm.llm import LLM
from openhands.sdk.profiles.agent_profile import OpenHandsAgentProfile

# --------------------------------------------------------------------------
# Fixed isolated identity constants. The coordinator's JWT issuer MUST sign
# with kid/iss/aud matching these and scope "api"; the private key stays
# entirely on the coordinator side.
# --------------------------------------------------------------------------
M9_KID = "m9-isolated"
M9_ISSUER = "m9-isolated-issuer"
M9_AUDIENCE = "m9-isolated-audience"

# Harmless deterministic test model name. The coordinator's loopback
# OpenAI-compatible endpoint must answer any model name deterministically;
# no real inference is ever targeted.
M9_TEST_MODEL = "openai/m9-deterministic"

LLM_PROFILE_NAME = "m9-isolated-llm"
AGENT_PROFILE_NAME = "m9-isolated-agent"

_M9_PERSONA = (
    "You are an isolated acceptance-test agent for a synthetic Dark Forest "
    "M9 deployment. Respond briefly and deterministically. Never attempt "
    "real-world actions, network access, or credential use."
)

# Deterministic profile-id namespace (fixed, synthetic).
_PROFILE_ID_NAMESPACE = uuid.UUID("6f9c1a86-5b0d-5a2c-9d77-4d9e2f6a1c43")

_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")


class LocalConfigError(ValueError):
    """Invalid isolated-config input. Message never carries key material."""


def _validated_path(value: pathlib.Path, name: str) -> pathlib.Path:
    if not isinstance(value, pathlib.Path):
        raise LocalConfigError(f"{name} must be a pathlib.Path")
    if not value.is_absolute():
        raise LocalConfigError(f"{name} must be an absolute path")
    if ".." in value.parts:
        raise LocalConfigError(f"{name} must not contain '..'")
    return value


def _validated_url(value: str, name: str) -> str:
    if not isinstance(value, str) or not value:
        raise LocalConfigError(f"{name} must be a non-empty string")
    parsed = urlparse(value)
    if not re.fullmatch(r'http://127\.0\.0\.1:[1-9][0-9]{1,4}/v1', value) or not parsed.port:
        raise LocalConfigError(f"{name} must be the isolated loopback responder")
    return value


def _validated_port(port: int) -> int:
    if not isinstance(port, int) or isinstance(port, bool) or not 1 <= port <= 65535:
        raise LocalConfigError("port must be an integer in 1..65535")
    return port


def make_config(
    state: pathlib.Path,
    workspace: pathlib.Path,
    public_key: str,
    port: int,
    model_url: str,
) -> Config:
    """Build the genuine isolated Config. No side effects on the filesystem.

    ``state`` anchors ALL server state; ``workspace`` is the isolated
    LocalWorkspace target used as the server's default workspace path;
    ``public_key`` is a PEM public key (ES384/EdDSA; private keys are
    rejected by the genuine validator and pre-checked here); ``port`` is
    validated but binding belongs to the launcher (loopback 127.0.0.1);
    ``model_url`` is validated here and consumed by ``provision_profile``.
    """
    state = _validated_path(state, "state")
    workspace = _validated_path(workspace, "workspace")
    _validated_port(port)
    _validated_url(model_url, "model_url")
    if not isinstance(public_key, str) or not public_key.strip():
        raise LocalConfigError("public_key must be a non-empty PEM string")
    if "PRIVATE KEY" in public_key:
        raise LocalConfigError("public_key must not be private key material")

    return Config(
        # No shared credential of any kind: JWT-only authentication.
        session_api_keys=[],
        session_api_key_hashes=[],
        auth_public_keys=[
            AuthPublicKey(
                kid=M9_KID,
                public_key=public_key,
                issuer=M9_ISSUER,
                audience=M9_AUDIENCE,
                scopes=[API_SCOPE],
            )
        ],
        auth_disabled=False,
        trust_forwarded_headers=False,
        allow_cors_origins=[],
        # All state under `state`.
        conversations_path=state / "conversations",
        workspace_path=workspace,
        conversation_worktree_root=state / "worktrees",
        bash_events_dir=state / "bash_events",
        static_files_path=None,
        # No external delivery or discovery surfaces.
        webhooks=[],
        registered_marketplaces=[],
        enable_vscode=False,
        enable_browser=False,
        # Isolated local runtime; df_native.install requires non-selectable.
        conversation_runtime="local",
        conversation_runtime_selectable=False,
        deferred_init=False,
        # No telemetry of any kind.
        telemetry=TelemetrySpec(exporter="none"),
        # Single instance: leasing off is the genuine supported choice.
        lease_ttl_seconds=0.0,
        # No secret key: nothing to encrypt, nothing to leak.
        secret_key=None,
        web_url=None,
    )


async def provision_profile(app, workspace: pathlib.Path, model_url: str) -> str:
    """Provision the genuine isolated LLM + agent profiles. Call in lifespan.

    Uses the app's own ``ServerStores`` (same ``OH_PERSISTENCE_DIR`` the
    server uses), saves an api-key-free LLM profile bound to ``model_url``
    and a bare CodeActAgent profile referencing it, and returns the agent
    profile's deterministic UUID string for ``m9.profiles`` seeding.
    """
    workspace = _validated_path(workspace, "workspace")
    model_url = _validated_url(model_url, "model_url")
    # The LocalWorkspace creation target must exist.
    workspace.mkdir(parents=True, exist_ok=True)

    context = server_context_of(app)
    stores = context.stores

    llm = LLM(
        model=M9_TEST_MODEL,
        base_url=model_url,
        api_key=None,  # No credential: the loopback endpoint is deterministic.
        num_retries=1,
        stream=False,
        usage_id=AGENT_PROFILE_NAME,
    )
    stores.llm_profiles.save(LLM_PROFILE_NAME, llm, include_secrets=False)

    profile_id = uuid.uuid5(
        _PROFILE_ID_NAMESPACE, f"{AGENT_PROFILE_NAME}:{workspace}:{model_url}"
    )
    profile = OpenHandsAgentProfile(
        id=profile_id,
        name=AGENT_PROFILE_NAME,
        llm_profile_ref=LLM_PROFILE_NAME,
        available_llm_profile_refs=[LLM_PROFILE_NAME],
        agent="CodeActAgent",
        tools=[],  # Explicitly bare: no tool surface at all.
        persona=_M9_PERSONA,
        mcp_server_refs=[],
        secret_refs=[],
        integration_refs=[],
    )
    if not _NAME_RE.match(profile.name) or not _NAME_RE.match(LLM_PROFILE_NAME):
        raise LocalConfigError("profile name violates the genuine name pattern")
    stores.agent_profiles.save(profile)
    return str(profile.id)
