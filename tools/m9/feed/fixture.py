"""Offline synthetic feed inputs for the private M9Scenario browser child."""
import json
import sys
from .feed import RootFeed


def main():
    root, child, scope = json.load(sys.stdin)
    def fetch(cid):
        assert cid in (root, child)
        return dict(id=cid, parent_conversation_id=None if cid == root else root,
            sub_conversation_ids=[child] if cid == root else [], tags={'forestroot':scope},
            execution_status='running', created_at='2025-01-01T00:00:00Z',
            workspace={'working_dir':'/synthetic/m9'})
    discovery = dict(scope=scope, roots=[root,root], pending=[])
    with RootFeed(':memory:', scope, '/synthetic/m9') as feed:
        report = feed.poll_roots(discovery, fetch)
        assert report['complete'] and report['created'] == 2
        batches = []
        assert feed.drain(lambda b: batches.append(b) or 204) == 6
        assert feed.poll_roots(discovery, fetch)['created'] == 0
        assert feed.pending_count() == 0
        json.dump(batches[0],sys.stdout)


if __name__ == '__main__':
    main()
