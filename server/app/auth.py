"""Single-user login. The password lives in the CT_PASSWORD environment variable."""
import hashlib
import hmac
import os
import secrets
import time
from datetime import datetime, timedelta, timezone

from fastapi import HTTPException, Request

from . import db

COOKIE = "ct_token"
SESSION_DAYS = 90
_fails: list[float] = []


def _hash(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def check_password(pw: str) -> bool:
    expected = os.environ.get("CT_PASSWORD", "")
    if not expected:
        raise HTTPException(500, "CT_PASSWORD is not set on the server")
    now = time.time()
    _fails[:] = [t for t in _fails if now - t < 900]
    if len(_fails) >= 8:
        raise HTTPException(429, "Too many wrong passwords. Try again in 15 minutes.")
    ok = hmac.compare_digest(pw.encode(), expected.encode())
    if not ok:
        _fails.append(now)
    return ok


def new_session(label: str) -> str:
    token = secrets.token_urlsafe(32)
    exp = datetime.now(timezone.utc) + timedelta(days=SESSION_DAYS)
    db.con().execute("INSERT INTO sessions VALUES (?,?,?,?)",
                     (_hash(token), db.now(), exp.isoformat(timespec="seconds"), label))
    db.con().commit()
    return token


def end_session(token: str):
    db.con().execute("DELETE FROM sessions WHERE token_hash=?", (_hash(token),))
    db.con().commit()


def token_from(request: Request):
    h = request.headers.get("authorization", "")
    if h.lower().startswith("bearer "):
        return h[7:].strip()
    return request.cookies.get(COOKIE)


def require(request: Request):
    token = token_from(request)
    if not token:
        raise HTTPException(401, "Not signed in")
    r = db.con().execute("SELECT expires FROM sessions WHERE token_hash=?", (_hash(token),)).fetchone()
    if not r or r["expires"] < db.now():
        raise HTTPException(401, "Session expired")
    return token
