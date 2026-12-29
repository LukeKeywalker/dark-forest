"""Operator provider module for the isolated M9 source build.

``source_patch.py`` installs the native boundary inside the genuine app
factory via ``df_native.install(app, config, df_provision.bind(config))``.
This module is that provider. It is a SIBLING agent_server module at build
time (copied next to df_native.py/df_creation.py/df_ownership.py); in this
repository it lives in ``tools/m9/native/backend/live/`` and the isolated
build must place it importable as ``openhands.agent_server.df_provision``.

Lifecycle: the isolated launcher builds the test-only binding and calls
``configure(binding)`` BEFORE the server starts; ``bind(config)`` is
then called by the app factory. A missing or misconfigured provider is a
startup error — the normal server is never an M9 fallback, and one scope per
process is enforced by ``df_native.install`` itself.
"""
from __future__ import annotations

_binding = None


class ProvisionError(RuntimeError):
    """Startup/provisioning failure. Never carries credentials or row data."""


def configure(binding) -> None:
    """Register the assembled binding. Exactly once per process."""
    global _binding
    if _binding is not None:
        raise ProvisionError("df_provision already configured for this process")
    scope = getattr(binding, "scope", None)
    if not isinstance(scope, str):
        raise ProvisionError("binding lacks a canonical scope")
    for name in ("allows", "observer", "pool", "sync_pool"):
        if getattr(binding, name, None) is None:
            raise ProvisionError(f"binding lacks {name}")
    _binding = binding


def bind(config):
    """App-factory entry point named by source_patch.py."""
    if _binding is None:
        raise ProvisionError("unconfigured M9 service")
    if getattr(config, "conversation_runtime_selectable", None):
        raise ProvisionError("config.conversation_runtime_selectable must be false")
    if not getattr(config, "auth_public_keys", None):
        raise ProvisionError("config.auth_public_keys must be configured")
    return _binding


def current():
    """Introspection for tests/diagnostics; None until configured."""
    return _binding
