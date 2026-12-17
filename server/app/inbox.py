"""Background jobs: Claude's update inbox, the snapshot outbox and nightly backups.

Inbox: JSON files dropped in CT_INBOX_DIR (synced from Google Drive) are applied
as one batch each, recorded in the audit log as actor 'claude', and can be
undone as a batch. Format is documented in docs/claude-updates.md.

Outbox: CT_OUTBOX_DIR/snapshot.json and snapshot.md are rewritten whenever data
changes, so Claude can read the current state before sending updates.
"""
import json
import os
import shutil
import sqlite3
import threading
import time
import traceback
import uuid
from datetime import date, datetime

from . import db

INBOX = os.environ.get("CT_INBOX_DIR", os.path.join(db.DATA_DIR, "inbox"))
OUTBOX = os.environ.get("CT_OUTBOX_DIR", os.path.join(db.DATA_DIR, "outbox"))
BACKUPS = os.environ.get("CT_BACKUP_DIR", os.path.join(db.DATA_DIR, "backups"))
FILES = os.path.join(db.DATA_DIR, "files")
POLL_SECONDS = int(os.environ.get("CT_POLL_SECONDS", "60"))
KEEP_BACKUPS = 30


class UpdateError(Exception):
    pass


def find_case(ref):
    if ref is None:
        return None
    if isinstance(ref, int) or (isinstance(ref, str) and ref.isdigit()):
        r = db.row("cases", int(ref))
        if r:
            return r["id"]
    s = str(ref).strip().lower()
    cases = db.rows("cases")
    for key in ("ref", "name"):
        hits = [c for c in cases if (c[key] or "").strip().lower() == s]
        if len(hits) == 1:
            return hits[0]["id"]
    hits = [c for c in cases if s in (c["ref"] or "").lower() or s in (c["name"] or "").lower()]
    if len(hits) == 1:
        return hits[0]["id"]
    if not hits:
        raise UpdateError(f"No case matches '{ref}'")
    raise UpdateError(f"'{ref}' matches more than one case: " + ", ".join(c["name"] for c in hits))


def _date(v, field):
    try:
        date.fromisoformat(str(v))
    except ValueError:
        raise UpdateError(f"{field} must be YYYY-MM-DD, got '{v}'")
    return str(v)


def apply_op(op, batch):
    kind = op.get("op")
    A = dict(actor="claude", batch=batch, commit=False)
    if kind == "add_case":
        s = op.get("set") or {}
        if not s.get("name"):
            raise UpdateError("add_case needs set.name")
        return db.insert("cases", s, **A)
    if kind == "update_case":
        return db.update("cases", find_case(op["case"]), op.get("set") or {}, **A)
    if kind == "add_deadline":
        return db.insert("deadlines", {
            "case_id": find_case(op.get("case")), "date": _date(op["date"], "date"),
            "time": op.get("time"), "label": op["label"], "kind": op.get("kind", "other")}, **A)
    if kind in ("update_deadline", "update_todo", "update_correspondence", "update_money"):
        tbl = kind.split("_", 1)[1]
        tbl = {"deadline": "deadlines", "todo": "todos"}.get(tbl, tbl)
        return db.update(tbl, int(op["id"]), op.get("set") or {}, **A)
    if kind == "complete_deadline":
        return db.update("deadlines", int(op["id"]), {"done": 1}, **A)
    if kind == "add_todo":
        return db.insert("todos", {
            "case_id": find_case(op.get("case")), "text": op["text"],
            "due": _date(op["due"], "due") if op.get("due") else None}, **A)
    if kind == "complete_todo":
        return db.update("todos", int(op["id"]), {"done": 1}, **A)
    if kind == "add_correspondence":
        cid = find_case(op["case"])
        d = {"case_id": cid, "date": _date(op["date"], "date"),
             "direction": op.get("direction", "in"), "party": op.get("party"),
             "method": op.get("method"), "summary": op["summary"]}
        if op.get("file"):
            src = os.path.join(INBOX, "files", os.path.basename(op["file"]))
            if not os.path.exists(src):
                raise UpdateError(f"Attachment {op['file']} not found in inbox/files")
            dest_dir = os.path.join(FILES, str(cid))
            os.makedirs(dest_dir, exist_ok=True)
            dest = os.path.join(dest_dir, f"{uuid.uuid4().hex[:8]}-{os.path.basename(src)}")
            shutil.move(src, dest)
            d["file_name"], d["file_path"] = os.path.basename(src), dest
        return db.insert("correspondence", d, **A)
    if kind == "add_money":
        return db.insert("money", {
            "case_id": find_case(op["case"]), "date": _date(op["date"], "date"),
            "kind": op["kind"], "amount": float(op["amount"]), "note": op.get("note")}, **A)
    raise UpdateError(f"Unknown op '{kind}'")


def process_file(path):
    name = os.path.basename(path)
    try:
        with open(path, encoding="utf-8") as f:
            upd = json.load(f)
    except Exception as e:
        _log(name, "failed", "Could not read file", str(e))
        _move(path, "failed")
        return
    batch = upd.get("id") or uuid.uuid4().hex
    summary = upd.get("summary", "")
    with db._lock:
        try:
            for i, op in enumerate(upd.get("ops", [])):
                try:
                    apply_op(op, batch)
                except (UpdateError, KeyError, ValueError) as e:
                    raise UpdateError(f"op {i + 1} ({op.get('op')}): {e}")
            db.con().execute("UPDATE audit SET summary=? WHERE batch=? AND summary IS NULL",
                             (summary, batch))
            db.con().commit()
            _log(name, "applied", summary, json.dumps({"batch": batch, "ops": len(upd.get('ops', []))}))
            _move(path, "processed")
        except Exception as e:
            db.con().rollback()
            _log(name, "failed", summary, str(e))
            _move(path, "failed")


def _log(file, status, summary, detail):
    db.con().execute("INSERT INTO inbox_log(ts,file,status,summary,detail) VALUES (?,?,?,?,?)",
                     (db.now(), file, status, summary, detail))
    db.con().commit()
    db._bump()


def _move(path, sub):
    d = os.path.join(INBOX, sub)
    os.makedirs(d, exist_ok=True)
    shutil.move(path, os.path.join(d, f"{datetime.now():%Y%m%d-%H%M%S}-{os.path.basename(path)}"))


def scan_inbox():
    os.makedirs(INBOX, exist_ok=True)
    for name in sorted(os.listdir(INBOX)):
        p = os.path.join(INBOX, name)
        if name.endswith(".json") and os.path.isfile(p):
            process_file(p)


def _ord(d):
    if not d:
        return ""
    x = date.fromisoformat(d)
    n = x.day
    suf = "th" if 11 <= n <= 13 else {1: "st", 2: "nd", 3: "rd"}.get(n % 10, "th")
    return f"{n}{suf} {x:%B %Y}"


def write_snapshot():
    os.makedirs(OUTBOX, exist_ok=True)
    data = db.everything()
    for c in data["correspondence"]:
        c.pop("file_path", None)
    data["inbox_log"] = db.rows("inbox_log", "1=1 ORDER BY id DESC LIMIT 50")
    data["generated"] = db.now()
    tmp = os.path.join(OUTBOX, "snapshot.json.tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=1, ensure_ascii=False)
    os.replace(tmp, os.path.join(OUTBOX, "snapshot.json"))

    lines = [f"# Case tracker snapshot", f"Generated {data['generated']}", ""]
    for c in sorted(data["cases"], key=lambda c: (c["stage"] in db.CLOSED_STAGES, c["name"].lower())):
        lines.append(f"## {c['name']} (case {c['id']})")
        lines.append(f"- Opponent: {c['opponent'] or ''}{' / ' + c['opponent_rep'] if c['opponent_rep'] else ''}")
        lines.append(f"- Ref: {c['ref'] or ''} | Type: {c['type'] or ''} | Stage: {c['stage']}")
        money = [f"{k} £{c[k]:,.2f}" for k in ("est_value", "offer", "paid") if c[k] is not None]
        if money:
            lines.append("- Money: " + ", ".join(money))
        if c["next_step"]:
            lines.append(f"- Next step: {c['next_step']}")
        if c["needs_check"]:
            lines.append(f"- NEEDS CHECK: {c['needs_check']}")
        for d in data["deadlines"]:
            if d["case_id"] == c["id"] and not d["done"]:
                lines.append(f"- Deadline (id {d['id']}): {_ord(d['date'])} {d['time'] or ''} {d['label']}")
        for t in data["todos"]:
            if t["case_id"] == c["id"] and not t["done"]:
                lines.append(f"- To-do (id {t['id']}): {t['text']}{' by ' + _ord(t['due']) if t['due'] else ''}")
        corr = [x for x in data["correspondence"] if x["case_id"] == c["id"]][-5:]
        for x in corr:
            lines.append(f"- {x['direction']} {_ord(x['date'])} {x['party'] or ''}: {x['summary']}")
        if c["notes"]:
            lines.append(f"- Notes: {c['notes']}")
        lines.append("")
    general = [t for t in data["todos"] if t["case_id"] is None and not t["done"]]
    if general:
        lines.append("## General to-dos")
        for t in general:
            lines.append(f"- To-do (id {t['id']}): {t['text']}{' by ' + _ord(t['due']) if t['due'] else ''}")
        lines.append("")
    with open(os.path.join(OUTBOX, "snapshot.md"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines))


def backup_now():
    os.makedirs(BACKUPS, exist_ok=True)
    dest = os.path.join(BACKUPS, f"case-tracker-{date.today().isoformat()}.db")
    out = sqlite3.connect(dest)
    with db._lock:
        db.con().backup(out)
    out.close()
    olds = sorted(f for f in os.listdir(BACKUPS) if f.startswith("case-tracker-") and f.endswith(".db"))
    for f in olds[:-KEEP_BACKUPS]:
        os.remove(os.path.join(BACKUPS, f))
    return dest


def _loop():
    seen = -1
    last_backup = None
    while True:
        try:
            scan_inbox()
            if db.version() != seen:
                seen = db.version()
                write_snapshot()
            today = date.today()
            if last_backup != today and datetime.now().hour >= 3:
                backup_now()
                last_backup = today
        except Exception:
            traceback.print_exc()
        time.sleep(POLL_SECONDS)


def start():
    threading.Thread(target=_loop, daemon=True, name="inbox").start()
