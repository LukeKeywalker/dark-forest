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
            CREATE TABLE IF NOT EXISTS managed(conversation TEXT PRIMARY KEY,action TEXT NOT NULL,changed REAL NOT NULL);
        """)
