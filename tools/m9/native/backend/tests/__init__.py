"""M9 native-backend lane: synthetic tests for the Dark Forest ownership
enforcement module destined for openhands-agent-server 1.69.0.

ISOLATED, SYNTHETIC ONLY. No live service, database, conversation content,
credentials or installation is touched. The genuine ``openhands`` packages
are NOT imported: a minimal stub surface (``openhands.sdk.errors``) is
injected so ``df_ownership`` loads standalone. Run (in the coordinator's
verification slot, not here)::

    cd tools/m9/native/backend && python3 -B -m unittest discover -s tests -v
"""
