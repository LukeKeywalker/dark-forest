"""Test-only native policy for the disposable two-individual server.

This policy is independent of Forest grants. Do not infer native permission
from ownership or a request header. Only the fixture supervisor supplies the
verified-subject allowlist, metadata verifier and loopback connection provider.
"""
from .binding import M9Binding


def _operation_to_policy(operation: str) -> str:
    return {'events': 'write.send_message', 'run': 'control.run',
            'pause': 'control.pause', 'interrupt': 'control.interrupt'}[operation]


def build_binding(scope, users, observer_digest, sync_pool, pool):
    if len(users) != 2 or {u['actor'] for u in users} != {'first', 'second'}:
        raise ValueError('expected two test actors')
    grants = {'read.view', *map(_operation_to_policy, ('events', 'pause', 'run', 'interrupt'))}
    policies = {u['subject']: frozenset(grants | ({'create'} if u['actor'] == 'first' else set()))
                for u in users}
    if len(policies) != 2:
        raise ValueError('expected distinct subjects')
    return M9Binding(scope, policies, frozenset([observer_digest]), pool, sync_pool)
