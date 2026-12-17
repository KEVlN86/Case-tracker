"""SQLite storage, audit log and undo."""
import json
import os
import sqlite3
import threading
from datetime import datetime, timezone

DATA_DIR = os.environ.get("CT_DATA_DIR", "/data")
DB_PATH = os.path.join(DATA_DIR, "case-tracker.db")

_lock = threading.RLock()
_version = 0  # bumped on every write; the snapshot writer watches it

SCHEMA = """
CREATE TABLE IF NOT EXISTS cases (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  opponent TEXT, opponent_rep TEXT, ref TEXT, type TEXT,
  stage TEXT NOT NULL DEFAULT 'Pre-action',
  est_value REAL, offer REAL, paid REAL,
  next_step TEXT, notes TEXT, needs_check TEXT,
  source TEXT DEFAULT 'kev',
  created_at TEXT, updated_at TEXT
);
CREATE TABLE IF NOT EXISTS deadlines (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_id INTEGER REFERENCES cases(id) ON DELETE CASCADE,
  date TEXT NOT NULL, time TEXT, label TEXT NOT NULL,
  kind TEXT DEFAULT 'other', done INTEGER DEFAULT 0, done_at TEXT,
  source TEXT DEFAULT 'kev', created_at TEXT, updated_at TEXT
);
CREATE TABLE IF NOT EXISTS todos (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_id INTEGER REFERENCES cases(id) ON DELETE CASCADE,
  text TEXT NOT NULL, due TEXT, done INTEGER DEFAULT 0, done_at TEXT,
  source TEXT DEFAULT 'kev', created_at TEXT, updated_at TEXT
);
CREATE TABLE IF NOT EXISTS correspondence (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_id INTEGER REFERENCES cases(id) ON DELETE CASCADE,
  date TEXT NOT NULL, direction TEXT DEFAULT 'in', party TEXT, method TEXT,
  summary TEXT NOT NULL, file_name TEXT, file_path TEXT,
  source TEXT DEFAULT 'kev', created_at TEXT, updated_at TEXT
);
CREATE TABLE IF NOT EXISTS money (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_id INTEGER REFERENCES cases(id) ON DELETE CASCADE,
  date TEXT NOT NULL, kind TEXT NOT NULL, amount REAL NOT NULL, note TEXT,
  source TEXT DEFAULT 'kev', created_at TEXT, updated_at TEXT
);
CREATE TABLE IF NOT EXISTS audit (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  ts TEXT, actor TEXT, action TEXT, tbl TEXT, row_id INTEGER,
  before TEXT, after TEXT, batch TEXT, summary TEXT, undone INTEGER DEFAULT 0
);
CREATE TABLE IF NOT EXISTS sessions (
  token_hash TEXT PRIMARY KEY, created TEXT, expires TEXT, label TEXT
);
CREATE TABLE IF NOT EXISTS inbox_log (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  ts TEXT, file TEXT, status TEXT, summary TEXT, detail TEXT
);
"""

TABLES = {
    "cases": ["name", "opponent", "opponent_rep", "ref", "type", "stage", "est_value",
              "offer", "paid", "next_step", "notes", "needs_check"],
    "deadlines": ["case_id", "date", "time", "label", "kind", "done", "done_at"],
    "todos": ["case_id", "text", "due", "done", "done_at"],
    "correspondence": ["case_id", "date", "direction", "party", "method", "summary",
                       "file_name", "file_path"],
    "money": ["case_id", "date", "kind", "amount", "note"],
}

STAGES = ["Pre-action", "Response", "Issued / escalated", "Mediation / negotiation",
          "Hearing / decision", "Resolved", "Dropped"]
CLOSED_STAGES = {"Resolved", "Dropped"}
MONEY_KINDS = ["offer received", "offer made", "settlement agreed", "payment received",
               "fee paid", "fee refunded", "cost incurred"]


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def connect():
    os.makedirs(DATA_DIR, exist_ok=True)
    con = sqlite3.connect(DB_PATH, check_same_thread=False)
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA foreign_keys = ON")
    con.execute("PRAGMA journal_mode = WAL")
    return con


_con = None


def con():
    global _con
    if _con is None:
        _con = connect()
        _con.executescript(SCHEMA)
        _con.commit()
    return _con


def version():
    return _version


def _bump():
    global _version
    _version += 1


def row(tbl, rid):
    r = con().execute(f"SELECT * FROM {tbl} WHERE id=?", (rid,)).fetchone()
    return dict(r) if r else None


def rows(tbl, where="1=1", args=()):
    return [dict(r) for r in con().execute(f"SELECT * FROM {tbl} WHERE {where}", args)]


def _clean(tbl, data):
    allowed = TABLES[tbl]
    out = {k: data[k] for k in allowed if k in data}
    for k, v in list(out.items()):
        if isinstance(v, str):
            v = v.strip()
            out[k] = v if v != "" else None
        if k in ("done",):
            out[k] = 1 if v else 0
    return out


def _audit(actor, action, tbl, rid, before, after, batch=None, summary=None):
    con().execute(
        "INSERT INTO audit(ts,actor,action,tbl,row_id,before,after,batch,summary) VALUES (?,?,?,?,?,?,?,?,?)",
        (now(), actor, action, tbl, rid,
         json.dumps(before) if before else None,
         json.dumps(after) if after else None, batch, summary))


def insert(tbl, data, actor="kev", batch=None, commit=True):
    with _lock:
        d = _clean(tbl, data)
        d["source"] = actor
        d["created_at"] = d["updated_at"] = now()
        cols = ",".join(d)
        cur = con().execute(f"INSERT INTO {tbl}({cols}) VALUES ({','.join('?' * len(d))})",
                            list(d.values()))
        rid = cur.lastrowid
        after = row(tbl, rid)
        _audit(actor, "create", tbl, rid, None, after, batch)
        if commit:
            con().commit()
        _bump()
        return after


def update(tbl, rid, data, actor="kev", batch=None, commit=True):
    with _lock:
        before = row(tbl, rid)
        if not before:
            raise KeyError(f"{tbl} {rid} not found")
        d = _clean(tbl, data)
        if "done" in d:
            d["done_at"] = now() if d["done"] else None
        if not d:
            return before
        d["updated_at"] = now()
        sets = ",".join(f"{k}=?" for k in d)
        con().execute(f"UPDATE {tbl} SET {sets} WHERE id=?", [*d.values(), rid])
        after = row(tbl, rid)
        _audit(actor, "update", tbl, rid, before, after, batch)
        if commit:
            con().commit()
        _bump()
        return after


def delete(tbl, rid, actor="kev", batch=None):
    with _lock:
        before = row(tbl, rid)
        if not before:
            raise KeyError(f"{tbl} {rid} not found")
        children = []
        if tbl == "cases":
            for t in ("deadlines", "todos", "correspondence", "money"):
                children += [(t, r) for r in rows(t, "case_id=?", (rid,))]
        con().execute(f"DELETE FROM {tbl} WHERE id=?", (rid,))
        _audit(actor, "delete", tbl, rid, {"row": before, "children": children}, None, batch)
        con().commit()
        _bump()
        return before


def _upsert(tbl, r):
    """Insert, or update in place. Never REPLACE: that deletes first and cascades to child rows."""
    cols = ",".join(r)
    sets = ",".join(f"{k}=excluded.{k}" for k in r if k != "id")
    con().execute(f"INSERT INTO {tbl}({cols}) VALUES ({','.join('?' * len(r))}) "
                  f"ON CONFLICT(id) DO UPDATE SET {sets}", list(r.values()))


_restore = _upsert


def undo(audit_id, actor="kev"):
    """Reverse one audit entry. Returns a short description."""
    with _lock:
        a = con().execute("SELECT * FROM audit WHERE id=?", (audit_id,)).fetchone()
        if not a:
            raise KeyError("audit entry not found")
        a = dict(a)
        if a["undone"]:
            raise ValueError("already undone")
        tbl, rid = a["tbl"], a["row_id"]
        if a["action"] == "create":
            con().execute(f"DELETE FROM {tbl} WHERE id=?", (rid,))
        elif a["action"] == "update":
            _restore(tbl, json.loads(a["before"]))
        elif a["action"] == "delete":
            b = json.loads(a["before"])
            _restore(tbl, b["row"])
            for t, r in b.get("children", []):
                _restore(t, r)
        else:
            raise ValueError("cannot undo this action")
        con().execute("UPDATE audit SET undone=1 WHERE id=?", (audit_id,))
        _audit(actor, "undo", tbl, rid, None, None, summary=f"Undid #{audit_id}")
        con().commit()
        _bump()
        return f"Undid {a['action']} on {tbl} {rid}"


def undo_batch(batch, actor="kev"):
    ids = [r["id"] for r in con().execute(
        "SELECT id FROM audit WHERE batch=? AND undone=0 AND action IN ('create','update','delete') ORDER BY id DESC",
        (batch,))]
    for i in ids:
        undo(i, actor)
    return len(ids)


def everything():
    return {t: rows(t, "1=1 ORDER BY id") for t in TABLES}


def import_data(data, replace=False, actor="import"):
    """Load a full export. Keeps the ids in the file so references hold."""
    with _lock:
        c = con()
        if replace:
            for t in ("money", "correspondence", "todos", "deadlines", "cases"):
                c.execute(f"DELETE FROM {t}")
        counts = {}
        for t in ("cases", "deadlines", "todos", "correspondence", "money"):
            n = 0
            for r in data.get(t, []):
                d = _clean(t, r)
                if "id" in r:
                    d["id"] = r["id"]
                d["source"] = r.get("source") or actor
                d["created_at"] = r.get("created_at") or now()
                d["updated_at"] = now()
                _upsert(t, d)
                n += 1
            counts[t] = n
        _audit(actor, "import", "all", None, None, counts, summary=f"Imported {counts}")
        c.commit()
        _bump()
        return counts
