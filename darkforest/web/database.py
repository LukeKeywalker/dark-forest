"""Initialize the dashboard SQLite database, including existing installations."""

import sqlite3
from contextlib import closing

from . import history_explanations, settings


def setup():
    with closing(sqlite3.connect(settings.DB)) as db:
        db.executescript(history_explanations.SCHEMA)
        db.executescript("""PRAGMA journal_mode=WAL;
            CREATE TABLE IF NOT EXISTS events(id TEXT PRIMARY KEY,node TEXT,t REAL,kind TEXT,data TEXT);
            CREATE INDEX IF NOT EXISTS timeline ON events(node,t,id);
            CREATE INDEX IF NOT EXISTS wait_timeline ON events(node,t) WHERE kind='wait timing';
            CREATE INDEX IF NOT EXISTS canvas_state_timeline ON events(node,t,id)
                WHERE node GLOB 'canvas:*' AND json_extract(data,'$.state') IS NOT NULL;
            CREATE TABLE IF NOT EXISTS nodes(node TEXT PRIMARY KEY,born REAL,fields TEXT);
            CREATE TABLE IF NOT EXISTS managed(conversation TEXT PRIMARY KEY,action TEXT NOT NULL,changed REAL NOT NULL,event_id TEXT);
        """)
        with db:
            db.execute("BEGIN IMMEDIATE")
            if "event_id" not in {row[1] for row in db.execute("PRAGMA table_info(managed)")}:
                db.execute("ALTER TABLE managed ADD COLUMN event_id TEXT")
                # Legacy rows carried no source ID. If native metadata explains this
                # row, recover the winning field clock; keep local actions and deletes.
                db.execute("""UPDATE managed AS m SET
                    (action,event_id) = (
                        SELECT CASE WHEN json_extract(n.fields,'$.archived[2]') THEN 'archive' ELSE 'active' END,
                               json_extract(n.fields,'$.archived[1]') FROM nodes n
                        WHERE n.node='canvas:' || m.conversation)
                    WHERE m.action!='delete' AND EXISTS (
                        SELECT 1 FROM nodes n JOIN events e ON e.node=n.node
                        WHERE n.node='canvas:' || m.conversation
                          AND json_extract(n.fields,'$.archived[0]')=m.changed
                          AND e.t=m.changed AND e.kind='metadata'
                          AND json_extract(e.data,'$.archived')=(m.action='archive'))""")
