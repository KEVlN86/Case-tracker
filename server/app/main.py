import json
import os
import uuid

from fastapi import Depends, FastAPI, File, Form, HTTPException, Request, Response, UploadFile
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles

from . import auth, db, inbox

app = FastAPI(title="Case Tracker", docs_url=None, redoc_url=None)
STATIC = os.path.join(os.path.dirname(__file__), "static")
SECURE_COOKIE = os.environ.get("CT_SECURE_COOKIE", "1") == "1"


@app.on_event("startup")
def startup():
    db.con()
    inbox.start()


@app.get("/health")
def health():
    return {"ok": True}


# ---------- auth ----------
@app.post("/api/login")
async def login(request: Request, response: Response):
    body = await request.json()
    if not auth.check_password(body.get("password", "")):
        raise HTTPException(401, "Wrong password")
    token = auth.new_session(body.get("device", "browser"))
    response.set_cookie(auth.COOKIE, token, max_age=auth.SESSION_DAYS * 86400, httponly=True,
                        samesite="strict", secure=SECURE_COOKIE)
    return {"token": token}


@app.post("/api/logout")
def logout(response: Response, token=Depends(auth.require)):
    auth.end_session(token)
    response.delete_cookie(auth.COOKIE)
    return {"ok": True}


@app.get("/api/me")
def me(token=Depends(auth.require)):
    return {"ok": True, "stages": db.STAGES, "money_kinds": db.MONEY_KINDS}


# ---------- data ----------
@app.get("/api/all")
def all_data(token=Depends(auth.require)):
    data = db.everything()
    for c in data["correspondence"]:
        c["has_file"] = bool(c.pop("file_path", None))
    data["server_time"] = db.now()
    data["stages"] = db.STAGES
    data["money_kinds"] = db.MONEY_KINDS
    return data


def _tbl(tbl):
    if tbl not in db.TABLES:
        raise HTTPException(404, "Unknown table")
    return tbl


@app.post("/api/upload/correspondence")
async def upload(case_id: int = Form(...), date: str = Form(...), summary: str = Form(...),
                 direction: str = Form("in"), party: str = Form(""), method: str = Form(""),
                 file: UploadFile | None = File(None), token=Depends(auth.require)):
    d = {"case_id": case_id, "date": date, "summary": summary, "direction": direction,
         "party": party, "method": method}
    if file and file.filename:
        folder = os.path.join(inbox.FILES, str(case_id))
        os.makedirs(folder, exist_ok=True)
        safe = os.path.basename(file.filename).replace("/", "_")
        path = os.path.join(folder, f"{uuid.uuid4().hex[:8]}-{safe}")
        with open(path, "wb") as f:
            while chunk := await file.read(1 << 20):
                f.write(chunk)
        d["file_name"], d["file_path"] = safe, path
    return db.insert("correspondence", d)


@app.get("/api/files/{rid}")
def get_file(rid: int, token=Depends(auth.require)):
    r = db.row("correspondence", rid)
    if not r or not r["file_path"] or not os.path.exists(r["file_path"]):
        raise HTTPException(404, "No file")
    return FileResponse(r["file_path"], filename=r["file_name"])


# ---------- history ----------
@app.get("/api/audit")
def audit(limit: int = 100, token=Depends(auth.require)):
    return db.rows("audit", "1=1 ORDER BY id DESC LIMIT ?", (limit,))


@app.post("/api/audit/{aid}/undo")
def undo(aid: int, token=Depends(auth.require)):
    try:
        return {"message": db.undo(aid)}
    except (KeyError, ValueError) as e:
        raise HTTPException(400, str(e))


@app.post("/api/batch/{batch}/undo")
def undo_batch(batch: str, token=Depends(auth.require)):
    return {"undone": db.undo_batch(batch)}


@app.get("/api/inbox-log")
def inbox_log(token=Depends(auth.require)):
    return db.rows("inbox_log", "1=1 ORDER BY id DESC LIMIT 100")


@app.post("/api/inbox/scan")
def scan(token=Depends(auth.require)):
    inbox.scan_inbox()
    return {"ok": True}


# ---------- import / export / backup ----------
@app.post("/api/import")
async def do_import(request: Request, replace: bool = False, token=Depends(auth.require)):
    data = await request.json()
    return db.import_data(data, replace=replace)


@app.get("/api/export")
def export(token=Depends(auth.require)):
    data = db.everything()
    for c in data["correspondence"]:
        c.pop("file_path", None)
    return JSONResponse(data, headers={
        "Content-Disposition": f'attachment; filename="case-tracker-export-{db.now()[:10]}.json"'})


@app.post("/api/backup")
def backup(token=Depends(auth.require)):
    return {"file": os.path.basename(inbox.backup_now())}


# ---------- generic CRUD (keep last so fixed paths win) ----------
@app.post("/api/{tbl}")
async def create(tbl: str, request: Request, token=Depends(auth.require)):
    data = await request.json()
    try:
        return db.insert(_tbl(tbl), data)
    except Exception as e:
        raise HTTPException(400, str(e))


@app.patch("/api/{tbl}/{rid}")
@app.post("/api/{tbl}/{rid}")  # same, for clients without PATCH (Android)
async def patch(tbl: str, rid: int, request: Request, token=Depends(auth.require)):
    data = await request.json()
    try:
        return db.update(_tbl(tbl), rid, data)
    except KeyError as e:
        raise HTTPException(404, str(e))


@app.delete("/api/{tbl}/{rid}")
def remove(tbl: str, rid: int, token=Depends(auth.require)):
    try:
        r = db.delete(_tbl(tbl), rid)
    except KeyError as e:
        raise HTTPException(404, str(e))
    if tbl == "correspondence" and r.get("file_path") and os.path.exists(r["file_path"]):
        pass  # keep the file so the delete can be undone
    return {"ok": True}



app.mount("/", StaticFiles(directory=STATIC, html=True), name="static")
