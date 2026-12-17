"use strict";
// Case Tracker web app. Plain JS, no build step.

const S = { data: null, caseFilter: "active", search: "" };
const $ = (s, el = document) => el.querySelector(s);
const main = () => $("#main");

// ---------- helpers ----------
const esc = (v) => String(v ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const MONTHS = ["January","February","March","April","May","June","July","August","September","October","November","December"];
const DAYS = ["Sun","Mon","Tue","Wed","Thu","Fri","Sat"];
function suffix(n) { if (n % 100 >= 11 && n % 100 <= 13) return "th"; return { 1: "st", 2: "nd", 3: "rd" }[n % 10] || "th"; }
function parseD(iso) { if (!iso) return null; const [y, m, d] = iso.slice(0, 10).split("-").map(Number); return new Date(y, m - 1, d); }
function ord(iso, opts = {}) {
  const d = parseD(iso); if (!d) return "";
  const n = d.getDate();
  const mon = opts.short ? MONTHS[d.getMonth()].slice(0, 3) : MONTHS[d.getMonth()];
  const thisYear = d.getFullYear() === new Date().getFullYear();
  return `${opts.day ? DAYS[d.getDay()] + " " : ""}${n}${suffix(n)} ${mon}${opts.short && thisYear ? "" : " " + d.getFullYear()}`;
}
function today() { const t = new Date(); return new Date(t.getFullYear(), t.getMonth(), t.getDate()); }
function todayIso() { const t = today(); return `${t.getFullYear()}-${String(t.getMonth() + 1).padStart(2, "0")}-${String(t.getDate()).padStart(2, "0")}`; }
function daysLeft(iso) { const d = parseD(iso); return d ? Math.round((d - today()) / 86400000) : null; }
function chip(iso, done) {
  if (done) return `<span class="chip green">Done</span>`;
  const n = daysLeft(iso); if (n === null) return "";
  if (n < 0) return `<span class="chip over">${-n} day${n === -1 ? "" : "s"} overdue</span>`;
  if (n === 0) return `<span class="chip over">Today</span>`;
  const cls = n <= 14 ? "red" : n <= 30 ? "amber" : "";
  return `<span class="chip ${cls}">${n === 1 ? "Tomorrow" : n + " days"}</span>`;
}
function money(v) { if (v === null || v === undefined || v === "") return "–"; const n = Number(v); return "£" + n.toLocaleString("en-GB", { minimumFractionDigits: n % 1 ? 2 : 0, maximumFractionDigits: 2 }); }
function claudeTag(r) { return r && r.source === "claude" ? ` <span class="chip claude" title="Added by Claude">Claude</span>` : ""; }
function toast(msg) { const t = $("#toast"); t.textContent = msg; t.hidden = false; clearTimeout(t._h); t._h = setTimeout(() => (t.hidden = true), 3500); }
const isClosed = (c) => c.stage === "Resolved" || c.stage === "Dropped";
const caseById = (id) => S.data.cases.find((c) => c.id === id);
const caseName = (id) => (caseById(id) || {}).name || "General";

// ---------- api ----------
async function api(path, opts = {}) {
  const o = { credentials: "same-origin", headers: {}, ...opts };
  if (o.body && !(o.body instanceof FormData)) { o.headers["Content-Type"] = "application/json"; o.body = JSON.stringify(o.body); }
  const r = await fetch(path, o);
  if (r.status === 401 && path !== "/api/login") { showLogin(); throw new Error("Signed out"); }
  if (!r.ok) { let m = r.statusText; try { m = (await r.json()).detail || m; } catch (e) {} throw new Error(m); }
  return r.headers.get("content-type")?.includes("json") ? r.json() : r;
}
async function load() { S.data = await api("/api/all"); }
async function mutate(fn, msg) {
  try { await fn(); await load(); render(); if (msg) toast(msg); }
  catch (e) { toast("Error: " + e.message); }
}

// ---------- modal forms ----------
function form(title, fields, values = {}, opts = {}) {
  return new Promise((resolve) => {
    const dlg = $("#modal"), f = $("#modal-form");
    f.innerHTML = `<h2>${esc(title)}</h2>` + fields.map((fd) => {
      const v = values[fd.k] ?? fd.def ?? "";
      let input;
      if (fd.type === "textarea") input = `<textarea name="${fd.k}">${esc(v)}</textarea>`;
      else if (fd.type === "select") input = `<select name="${fd.k}">${fd.options.map((o) => { const [val, lab] = Array.isArray(o) ? o : [o, o]; return `<option value="${esc(val)}" ${String(val) === String(v) ? "selected" : ""}>${esc(lab)}</option>`; }).join("")}</select>`;
      else if (fd.type === "file") input = `<input type="file" name="${fd.k}">`;
      else input = `<input type="${fd.type || "text"}" name="${fd.k}" value="${esc(v)}" ${fd.type === "number" ? 'step="0.01"' : ""} ${fd.req ? "required" : ""}>`;
      return `<label>${esc(fd.label)}${input}</label>`;
    }).join("") + `<div class="actions">${opts.del ? '<button class="btn danger" value="delete" formnovalidate style="margin-right:auto">Delete</button>' : ""}<button class="btn" value="cancel" formnovalidate>Cancel</button><button class="btn primary" value="ok">${esc(opts.ok || "Save")}</button></div>`;
    dlg.onclose = () => {
      const rv = dlg.returnValue;
      if (rv === "delete") return resolve({ _delete: true });
      if (rv !== "ok") return resolve(null);
      const out = {};
      for (const fd of fields) {
        const el = f.elements[fd.k];
        if (fd.type === "file") out[fd.k] = el.files[0] || null;
        else if (fd.type === "number") out[fd.k] = el.value === "" ? null : Number(el.value);
        else out[fd.k] = el.value;
      }
      resolve(out);
    };
    dlg.returnValue = "";
    dlg.showModal();
    const first = f.querySelector("input,textarea,select"); if (first) first.focus();
  });
}
async function confirmBox(msg) { const r = await form(msg, [], {}, { ok: "Yes" }); return !!r; }

const caseOpts = () => [["", "General (no case)"], ...S.data.cases.filter((c) => !isClosed(c)).sort((a, b) => a.name.localeCompare(b.name)).map((c) => [c.id, c.name])];
const F = {
  case: () => [
    { k: "name", label: "Matter name", req: true }, { k: "opponent", label: "Opponent" },
    { k: "opponent_rep", label: "Their representative" }, { k: "ref", label: "Ref / claim no." },
    { k: "type", label: "Type", type: "select", options: ["Court claim", "Pre-action", "Complaint", "Ombudsman", "Tribunal", "Family", "Other"] },
    { k: "stage", label: "Stage", type: "select", options: S.data.stages },
    { k: "est_value", label: "Estimated value (£)", type: "number" }, { k: "offer", label: "Offer on table (£)", type: "number" },
    { k: "paid", label: "Actually paid (£)", type: "number" }, { k: "next_step", label: "Next step" },
    { k: "needs_check", label: "Needs checking (leave blank if fine)" }, { k: "notes", label: "Notes", type: "textarea" }],
  deadline: (caseId) => [
    { k: "case_id", label: "Case", type: "select", options: caseOpts(), def: caseId ?? "" },
    { k: "label", label: "What's due", req: true }, { k: "date", label: "Date", type: "date", req: true },
    { k: "time", label: "Time (optional)", type: "time" },
    { k: "kind", label: "Type", type: "select", options: [["court", "Court / tribunal"], ["limitation", "Limitation"], ["response", "Response due"], ["ombudsman", "Ombudsman"], ["other", "Other"]], def: "other" }],
  todo: (caseId) => [
    { k: "case_id", label: "Case", type: "select", options: caseOpts(), def: caseId ?? "" },
    { k: "text", label: "To-do", req: true }, { k: "due", label: "Due (optional)", type: "date" }],
  corr: () => [
    { k: "date", label: "Date", type: "date", def: todayIso(), req: true },
    { k: "direction", label: "Direction", type: "select", options: [["in", "Received"], ["out", "Sent"], ["note", "Note / call"]] },
    { k: "party", label: "From / to" }, { k: "method", label: "Method", type: "select", options: ["", "Email", "Post", "Phone", "Portal", "In person"] },
    { k: "summary", label: "Summary", type: "textarea", req: true }, { k: "file", label: "Attachment (optional)", type: "file" }],
  money: () => [
    { k: "date", label: "Date", type: "date", def: todayIso(), req: true },
    { k: "kind", label: "Type", type: "select", options: S.data.money_kinds },
    { k: "amount", label: "Amount (£)", type: "number", req: true }, { k: "note", label: "Note" }],
};
const nullCase = (v) => { if (v.case_id === "") v.case_id = null; else if (v.case_id) v.case_id = Number(v.case_id); return v; };

async function addCase() { const v = await form("New case", F.case(), { stage: "Pre-action", type: "Court claim" }); if (v) mutate(async () => { const c = await api("/api/cases", { method: "POST", body: v }); location.hash = "#/case/" + c.id; }, "Case added"); }
async function editCase(c) {
  const v = await form("Edit case", F.case(), c, { del: true }); if (!v) return;
  if (v._delete) { if (await confirmBox(`Delete ${c.name} and everything in it?`)) mutate(async () => { await api(`/api/cases/${c.id}`, { method: "DELETE" }); location.hash = "#/cases"; }, "Deleted. Undo it from Activity."); return; }
  mutate(() => api(`/api/cases/${c.id}`, { method: "PATCH", body: v }), "Saved");
}
async function addDeadline(caseId) { const v = await form("New deadline", F.deadline(caseId)); if (v) mutate(() => api("/api/deadlines", { method: "POST", body: nullCase(v) }), "Deadline added"); }
async function editDeadline(d) { const v = await form("Edit deadline", F.deadline(d.case_id), d, { del: true }); if (!v) return; if (v._delete) return mutate(() => api(`/api/deadlines/${d.id}`, { method: "DELETE" }), "Deleted"); mutate(() => api(`/api/deadlines/${d.id}`, { method: "PATCH", body: nullCase(v) }), "Saved"); }
async function addTodo(caseId) { const v = await form("New to-do", F.todo(caseId)); if (v) mutate(() => api("/api/todos", { method: "POST", body: nullCase(v) }), "To-do added"); }
async function editTodo(t) { const v = await form("Edit to-do", F.todo(t.case_id), t, { del: true }); if (!v) return; if (v._delete) return mutate(() => api(`/api/todos/${t.id}`, { method: "DELETE" }), "Deleted"); mutate(() => api(`/api/todos/${t.id}`, { method: "PATCH", body: nullCase(v) }), "Saved"); }
function toggle(tbl, r) { mutate(() => api(`/api/${tbl}/${r.id}`, { method: "PATCH", body: { done: r.done ? 0 : 1 } })); }
async function addCorr(caseId) {
  const v = await form("Log correspondence", F.corr()); if (!v) return;
  const fd = new FormData(); fd.append("case_id", caseId);
  for (const k of ["date", "direction", "party", "method", "summary"]) fd.append(k, v[k] || "");
  if (v.file) fd.append("file", v.file);
  mutate(() => api("/api/upload/correspondence", { method: "POST", body: fd }), "Logged");
}
async function editCorr(x) { const fs = F.corr().filter((f) => f.k !== "file"); const v = await form("Edit correspondence", fs, x, { del: true }); if (!v) return; if (v._delete) return mutate(() => api(`/api/correspondence/${x.id}`, { method: "DELETE" }), "Deleted"); mutate(() => api(`/api/correspondence/${x.id}`, { method: "PATCH", body: v }), "Saved"); }
async function addMoney(caseId) { const v = await form("Money entry", F.money()); if (v) { v.case_id = caseId; mutate(() => api("/api/money", { method: "POST", body: v }), "Added"); } }
async function editMoney(m) { const v = await form("Edit money entry", F.money(), m, { del: true }); if (!v) return; if (v._delete) return mutate(() => api(`/api/money/${m.id}`, { method: "DELETE" }), "Deleted"); mutate(() => api(`/api/money/${m.id}`, { method: "PATCH", body: v }), "Saved"); }

// ---------- shared bits ----------
function nextDeadline(caseId) { return S.data.deadlines.filter((d) => d.case_id === caseId && !d.done).sort((a, b) => a.date.localeCompare(b.date))[0]; }
function upcoming(days) {
  const lim = days ?? 9999;
  const items = [
    ...S.data.deadlines.filter((d) => !d.done).map((d) => ({ t: "deadlines", r: d, date: d.date, label: d.label + (d.time ? ` (${d.time})` : "") })),
    ...S.data.todos.filter((t) => !t.done && t.due).map((t) => ({ t: "todos", r: t, date: t.due, label: t.text, todo: true })),
  ].filter((i) => daysLeft(i.date) <= lim);
  return items.sort((a, b) => a.date.localeCompare(b.date));
}
function itemLi(i, showCase = true) {
  return `<li>
    <button class="tick ${i.r.done ? "done" : ""}" data-tick="${i.t}:${i.r.id}" title="Mark done"></button>
    <div class="grow"><div class="title ${i.r.done ? "done-text" : ""}">${esc(i.label)}${claudeTag(i.r)}</div>
    <div class="sub">${[i.todo ? "To-do" : "", showCase ? `<a href="#/case/${i.r.case_id}">${esc(caseName(i.r.case_id))}</a>` : "", ord(i.date, { day: true })].filter(Boolean).join(" · ")}</div></div>
    ${chip(i.date, i.r.done)}
    <button class="btn link" data-edit="${i.t}:${i.r.id}">Edit</button></li>`;
}
function wire(el) {
  el.querySelectorAll("[data-tick]").forEach((b) => (b.onclick = () => { const [t, id] = b.dataset.tick.split(":"); toggle(t, S.data[t].find((r) => r.id == id)); }));
  el.querySelectorAll("[data-edit]").forEach((b) => (b.onclick = () => {
    const [t, id] = b.dataset.edit.split(":"); const r = S.data[t].find((x) => x.id == id);
    ({ deadlines: editDeadline, todos: editTodo, correspondence: editCorr, money: editMoney })[t](r);
  }));
  el.querySelectorAll("[data-go]").forEach((b) => (b.onclick = () => (location.hash = b.dataset.go)));
}

function totals(cases) {
  const active = cases.filter((c) => !isClosed(c)), resolved = cases.filter((c) => c.stage === "Resolved");
  const sum = (arr, k) => arr.reduce((s, c) => s + (Number(c[k]) || 0), 0);
  const resEst = sum(resolved.filter((c) => c.est_value > 0), "est_value"), resPaid = sum(resolved.filter((c) => c.est_value > 0), "paid");
  return { active: active.length, activeValue: sum(active, "est_value"), courtValue: sum(active.filter((c) => c.type === "Court claim"), "est_value"),
    offers: sum(active, "offer"), paid: sum(cases, "paid"), resEst, resPaid, rate: resEst ? resPaid / resEst : null };
}

// ---------- views ----------
function viewToday() {
  const d = S.data, t = totals(d.cases);
  const up = upcoming(30), overdue = up.filter((i) => daysLeft(i.date) < 0), soon = up.filter((i) => daysLeft(i.date) >= 0 && daysLeft(i.date) <= 14);
  const checks = d.cases.filter((c) => c.needs_check);
  const undated = d.todos.filter((x) => !x.done && !x.due);
  const noNext = d.cases.filter((c) => !isClosed(c) && !nextDeadline(c.id) && !d.todos.some((x) => x.case_id === c.id && !x.done));
  return `<div class="head"><div><h1>Today</h1><div class="muted">${ord(todayIso(), { day: true })}</div></div>
    <div class="row"><button class="btn" id="add-todo">+ To-do</button><button class="btn primary" id="add-dl">+ Deadline</button></div></div>
  <div class="grid g4" style="margin-bottom:14px">
    <div class="card stat ${overdue.length ? "red" : ""}"><div class="n">${overdue.length}</div><div class="l">Overdue</div></div>
    <div class="card stat"><div class="n">${soon.length}</div><div class="l">Due in 14 days</div></div>
    <div class="card stat"><div class="n">${t.active}</div><div class="l">Active matters</div></div>
    <div class="card stat"><div class="n">${money(t.offers)}</div><div class="l">Offers on the table</div></div>
  </div>
  <div class="grid g2">
    <div class="card"><h2>Coming up (next 30 days)</h2>${up.length ? `<ul class="list">${up.map((i) => itemLi(i)).join("")}</ul>` : `<div class="empty">Nothing due in the next 30 days.</div>`}</div>
    <div>
      <div class="card"><h2>Needs checking</h2>${checks.length ? `<ul class="list">${checks.map((c) => `<li class="case-row" data-go="#/case/${c.id}"><div class="grow"><div class="title">${esc(c.name)}</div><div class="sub">${esc(c.needs_check)}</div></div></li>`).join("")}</ul>` : `<div class="empty">All clear.</div>`}</div>
      <div class="card"><h2>To-dos with no date</h2>${undated.length ? `<ul class="list">${undated.slice(0, 8).map((x) => itemLi({ t: "todos", r: x, label: x.text })).join("")}</ul>${undated.length > 8 ? `<a href="#/todos">and ${undated.length - 8} more</a>` : ""}` : `<div class="empty">None.</div>`}</div>
      ${noNext.length ? `<div class="card"><h2>Active, nothing scheduled</h2><div class="small muted" style="margin-bottom:6px">No open deadline or to-do. Worth a look.</div>${noNext.map((c) => `<a class="chip accent" style="margin:0 6px 6px 0" href="#/case/${c.id}">${esc(c.name)}</a>`).join("")}</div>` : ""}
    </div>
  </div>`;
}
function afterToday(el) { $("#add-dl", el).onclick = () => addDeadline(); $("#add-todo", el).onclick = () => addTodo(); }

function viewCases() {
  const q = S.search.toLowerCase();
  let cs = S.data.cases.filter((c) => S.caseFilter === "all" || (S.caseFilter === "active" ? !isClosed(c) : isClosed(c)));
  if (q) cs = cs.filter((c) => [c.name, c.opponent, c.ref, c.opponent_rep].join(" ").toLowerCase().includes(q));
  cs.sort((a, b) => { const da = nextDeadline(a.id)?.date || "9999", db_ = nextDeadline(b.id)?.date || "9999"; return da.localeCompare(db_) || a.name.localeCompare(b.name); });
  return `<div class="head"><h1>Cases</h1><button class="btn primary" id="add-case">+ New case</button></div>
  <div class="toolbar"><div class="seg">${["active", "closed", "all"].map((f) => `<button data-f="${f}" class="${S.caseFilter === f ? "on" : ""}">${f[0].toUpperCase() + f.slice(1)}</button>`).join("")}</div>
  <input class="search" id="search" placeholder="Search name, opponent, ref" value="${esc(S.search)}"></div>
  <div class="card"><ul class="list">${cs.map((c) => { const nd = nextDeadline(c.id); return `<li class="case-row" data-go="#/case/${c.id}">
    <div class="grow"><div class="title">${esc(c.name)} ${c.needs_check ? '<span class="chip amber">Check</span>' : ""}</div>
    <div class="sub">${esc(c.opponent || "")}${c.ref ? " · " + esc(c.ref) : ""}</div>
    <div class="sub">${esc(c.stage)}${nd ? ` · ${esc(nd.label)}, ${ord(nd.date, { short: true })}` : ""}</div></div>
    ${nd ? chip(nd.date) : ""}</li>`; }).join("") || `<div class="empty">No cases.</div>`}</ul></div>`;
}
function afterCases(el) {
  $("#add-case", el).onclick = addCase;
  el.querySelectorAll("[data-f]").forEach((b) => (b.onclick = () => { S.caseFilter = b.dataset.f; render(); }));
  const s = $("#search", el); s.oninput = () => { S.search = s.value; const pos = s.selectionStart; render(); const n = $("#search"); n.focus(); n.setSelectionRange(pos, pos); };
}

function viewCase(id) {
  const c = caseById(id); if (!c) return `<div class="card">Case not found. <a href="#/cases">Back to cases</a></div>`;
  const d = S.data, si = d.stages.indexOf(c.stage);
  const dls = d.deadlines.filter((x) => x.case_id === id).sort((a, b) => a.done - b.done || a.date.localeCompare(b.date));
  const tds = d.todos.filter((x) => x.case_id === id).sort((a, b) => a.done - b.done || (a.due || "9").localeCompare(b.due || "9"));
  const cor = d.correspondence.filter((x) => x.case_id === id).sort((a, b) => b.date.localeCompare(a.date) || b.id - a.id);
  const mon = d.money.filter((x) => x.case_id === id).sort((a, b) => b.date.localeCompare(a.date));
  return `<div class="head"><div><a href="#/cases" class="small">← Cases</a><h1>${esc(c.name)}</h1>
    <div class="muted">${esc(c.opponent || "")}${c.opponent_rep ? " · " + esc(c.opponent_rep) : ""}${c.ref ? " · " + esc(c.ref) : ""}</div></div>
    <div class="row"><select id="stage" style="width:auto">${d.stages.map((s) => `<option ${s === c.stage ? "selected" : ""}>${esc(s)}</option>`).join("")}</select>
    <button class="btn" id="edit-case">Edit</button></div></div>
  ${c.stage !== "Dropped" ? `<div class="stages">${d.stages.slice(0, 6).map((s, i) => `<span class="${i <= si ? "on" : ""}" title="${esc(s)}"></span>`).join("")}</div>` : ""}
  ${c.needs_check ? `<div class="banner amber"><span><b>Needs checking:</b> ${esc(c.needs_check)}</span><button class="btn sm" id="checked">Mark checked</button></div>` : ""}
  <div class="grid g2">
    <div class="card"><h2>Overview</h2><dl class="kv">
      <dt>Type</dt><dd>${esc(c.type || "")}</dd><dt>Stage</dt><dd>${esc(c.stage)}</dd>
      <dt>Next step</dt><dd>${esc(c.next_step || "–")}</dd>
      <dt>Estimated value</dt><dd>${money(c.est_value)}</dd><dt>Offer on table</dt><dd>${money(c.offer)}</dd><dt>Paid</dt><dd>${money(c.paid)}</dd>
      ${c.notes ? `<dt>Notes</dt><dd>${esc(c.notes)}</dd>` : ""}</dl></div>
    <div>
      <div class="card"><div class="head" style="margin:0 0 6px"><h2>Deadlines</h2><button class="btn sm" id="add-dl">+ Add</button></div>
        ${dls.length ? `<ul class="list">${dls.map((x) => itemLi({ t: "deadlines", r: x, date: x.date, label: x.label + (x.time ? ` (${x.time})` : "") }, false)).join("")}</ul>` : `<div class="empty">None.</div>`}</div>
      <div class="card"><div class="head" style="margin:0 0 6px"><h2>To-dos</h2><button class="btn sm" id="add-todo">+ Add</button></div>
        ${tds.length ? `<ul class="list">${tds.map((x) => `<li><button class="tick ${x.done ? "done" : ""}" data-tick="todos:${x.id}"></button><div class="grow"><div class="title ${x.done ? "done-text" : ""}">${esc(x.text)}${claudeTag(x)}</div>${x.due ? `<div class="sub">${ord(x.due, { day: true })}</div>` : ""}</div>${x.due ? chip(x.due, x.done) : ""}<button class="btn link" data-edit="todos:${x.id}">Edit</button></li>`).join("")}</ul>` : `<div class="empty">None.</div>`}</div>
    </div>
  </div>
  <div class="card" style="margin-top:14px"><div class="head" style="margin:0 0 6px"><h2>Correspondence</h2><button class="btn sm" id="add-corr">+ Log</button></div>
    ${cor.length ? `<ul class="list timeline">${cor.map((x) => `<li><span class="dir ${x.direction}">${{ in: "IN", out: "OUT", note: "NOTE" }[x.direction] || ""}</span>
      <div class="grow"><div class="sub">${ord(x.date, { day: true })}${x.party ? " · " + esc(x.party) : ""}${x.method ? " · " + esc(x.method) : ""}${claudeTag(x)}</div>
      <div class="pre">${esc(x.summary)}</div>${x.has_file ? `<a href="/api/files/${x.id}" target="_blank">📎 ${esc(x.file_name)}</a>` : ""}</div>
      <button class="btn link" data-edit="correspondence:${x.id}">Edit</button></li>`).join("")}</ul>` : `<div class="empty">Nothing logged yet.</div>`}</div>
  <div class="card"><div class="head" style="margin:0 0 6px"><h2>Money log</h2><button class="btn sm" id="add-money">+ Add</button></div>
    ${mon.length ? `<table><thead><tr><th>Date</th><th>Type</th><th class="num">Amount</th><th class="hide-m">Note</th><th></th></tr></thead><tbody>${mon.map((m) => `<tr><td>${ord(m.date, { short: true })}</td><td>${esc(m.kind)}${claudeTag(m)}</td><td class="num">${money(m.amount)}</td><td class="hide-m">${esc(m.note || "")}</td><td><button class="btn link" data-edit="money:${m.id}">Edit</button></td></tr>`).join("")}</tbody></table>` : `<div class="empty">No entries. Offers, payments and fees go here.</div>`}</div>`;
}
function afterCase(el, id) {
  const c = caseById(id); if (!c) return;
  $("#edit-case", el).onclick = () => editCase(c);
  $("#stage", el).onchange = (e) => mutate(() => api(`/api/cases/${id}`, { method: "PATCH", body: { stage: e.target.value } }), "Stage updated");
  const ch = $("#checked", el); if (ch) ch.onclick = () => mutate(() => api(`/api/cases/${id}`, { method: "PATCH", body: { needs_check: "" } }), "Marked checked");
  $("#add-dl", el).onclick = () => addDeadline(id); $("#add-todo", el).onclick = () => addTodo(id);
  $("#add-corr", el).onclick = () => addCorr(id); $("#add-money", el).onclick = () => addMoney(id);
}

function viewDeadlines() {
  const open = upcoming().filter((i) => i.t === "deadlines");
  const done = S.data.deadlines.filter((d) => d.done).sort((a, b) => b.date.localeCompare(a.date)).slice(0, 20);
  return `<div class="head"><h1>Deadlines</h1><button class="btn primary" id="add-dl">+ Deadline</button></div>
  <div class="card"><h2>Open</h2>${open.length ? `<ul class="list">${open.map((i) => itemLi(i)).join("")}</ul>` : `<div class="empty">None.</div>`}</div>
  <div class="card"><h2>Recently done</h2>${done.length ? `<ul class="list">${done.map((d) => itemLi({ t: "deadlines", r: d, date: d.date, label: d.label })).join("")}</ul>` : `<div class="empty">None.</div>`}</div>`;
}
function viewTodos() {
  const open = S.data.todos.filter((t) => !t.done), groups = {};
  for (const t of open) (groups[t.case_id ?? 0] ||= []).push(t);
  const keys = Object.keys(groups).sort((a, b) => caseName(+a).localeCompare(caseName(+b)));
  return `<div class="head"><h1>To-dos</h1><button class="btn primary" id="add-todo">+ To-do</button></div>
  ${keys.length ? keys.map((k) => `<div class="card"><h2>${k == 0 ? "General" : `<a href="#/case/${k}">${esc(caseName(+k))}</a>`}</h2><ul class="list">${groups[k].sort((a, b) => (a.due || "9").localeCompare(b.due || "9")).map((t) => `<li><button class="tick" data-tick="todos:${t.id}"></button><div class="grow"><div class="title">${esc(t.text)}${claudeTag(t)}</div>${t.due ? `<div class="sub">${ord(t.due, { day: true })}</div>` : ""}</div>${t.due ? chip(t.due) : ""}<button class="btn link" data-edit="todos:${t.id}">Edit</button></li>`).join("")}</ul></div>`).join("") : `<div class="card empty">Nothing to do. Nice.</div>`}`;
}
function viewMoney() {
  const cs = S.data.cases, t = totals(cs);
  const order = [...cs].sort((a, b) => isClosed(a) - isClosed(b) || (b.est_value || 0) - (a.est_value || 0));
  const st = S.data.stages.map((s) => { const x = cs.filter((c) => c.stage === s); return { s, n: x.length, v: x.reduce((a, c) => a + (c.est_value || 0), 0), p: x.reduce((a, c) => a + (c.paid || 0), 0) }; });
  return `<div class="head"><h1>Money</h1></div>
  <div class="grid g4" style="margin-bottom:14px">
    <div class="card stat"><div class="n">${money(t.activeValue)}</div><div class="l">Estimated value, active</div></div>
    <div class="card stat"><div class="n">${money(t.courtValue)}</div><div class="l">of which issued court claims</div></div>
    <div class="card stat"><div class="n">${money(t.offers)}</div><div class="l">Offers / agreed on the table</div></div>
    <div class="card stat"><div class="n">${money(t.paid)}</div><div class="l">Actually paid to date</div></div>
  </div>
  <div class="card"><h2>By stage</h2><table><thead><tr><th>Stage</th><th class="num">Matters</th><th class="num">Est. value</th><th class="num">Paid</th></tr></thead><tbody>
    ${st.map((r) => `<tr><td>${esc(r.s)}</td><td class="num">${r.n}</td><td class="num">${money(r.v)}</td><td class="num">${money(r.p)}</td></tr>`).join("")}</tbody>
    <tfoot><tr><td>Total</td><td class="num">${cs.length}</td><td class="num">${money(st.reduce((a, r) => a + r.v, 0))}</td><td class="num">${money(st.reduce((a, r) => a + r.p, 0))}</td></tr></tfoot></table>
    <div class="small muted" style="margin-top:8px">Resolved claims: ${money(t.resEst)} estimated, ${money(t.resPaid)} paid${t.rate !== null ? `, recovery rate ${Math.round(t.rate * 100)}%` : ""}.</div></div>
  <div class="card"><h2>By case</h2><table><thead><tr><th>Case</th><th class="num">Est.</th><th class="num">Offer</th><th class="num">Paid</th></tr></thead><tbody>
    ${order.map((c) => `<tr class="case-row" data-go="#/case/${c.id}"><td>${esc(c.name)}${isClosed(c) ? ` <span class="chip">${esc(c.stage)}</span>` : ""}</td><td class="num">${money(c.est_value)}</td><td class="num">${money(c.offer)}</td><td class="num">${money(c.paid)}</td></tr>`).join("")}</tbody></table></div>`;
}

async function viewActivity(el) {
  el.innerHTML = `<div class="loading">Loading…</div>`;
  const [audit, inbox] = await Promise.all([api("/api/audit?limit=150"), api("/api/inbox-log")]);
  const describe = (a) => {
    const r = JSON.parse(a.after || "null") || (JSON.parse(a.before || "null") || {}).row || JSON.parse(a.before || "null") || {};
    const what = { cases: "case", deadlines: "deadline", todos: "to-do", correspondence: "correspondence", money: "money entry" }[a.tbl] || a.tbl;
    const label = r.name || r.label || r.text || r.summary || r.kind || "";
    return a.summary && !label ? a.summary : `${a.action === "create" ? "Added" : a.action === "update" ? "Changed" : a.action === "delete" ? "Deleted" : a.action} ${what}${label ? ": " + String(label).slice(0, 80) : ""}`;
  };
  el.innerHTML = `<div class="head"><h1>Activity</h1><button class="btn" id="scan">Check Claude inbox now</button></div>
  <div class="card"><h2>Updates from Claude</h2>${inbox.length ? `<ul class="list">${inbox.slice(0, 20).map((i) => { const det = i.status === "applied" ? JSON.parse(i.detail || "{}") : {}; return `<li><div class="grow"><div class="title">${esc(i.summary || i.file)}</div><div class="sub">${esc(i.ts.replace("T", " ").slice(0, 16))} · ${esc(i.file)}${i.status === "failed" ? " · " + esc(i.detail) : ""}</div></div><span class="chip ${i.status === "applied" ? "green" : "red"}">${esc(i.status)}</span>${det.batch ? `<button class="btn sm" data-ub="${esc(det.batch)}">Undo all</button>` : ""}</li>`; }).join("")}</ul>` : `<div class="empty">Nothing received yet.</div>`}</div>
  <div class="card"><h2>History</h2><ul class="list">${audit.map((a) => `<li><div class="grow"><div class="title ${a.undone ? "done-text" : ""}">${esc(describe(a))}</div><div class="sub">${esc(a.ts.replace("T", " ").slice(0, 16))} · ${a.actor === "claude" ? '<span class="chip claude">Claude</span>' : esc(a.actor)}</div></div>${!a.undone && ["create", "update", "delete"].includes(a.action) ? `<button class="btn sm" data-undo="${a.id}">Undo</button>` : ""}</li>`).join("")}</ul></div>`;
  el.querySelectorAll("[data-undo]").forEach((b) => (b.onclick = () => mutate(() => api(`/api/audit/${b.dataset.undo}/undo`, { method: "POST" }), "Undone")));
  el.querySelectorAll("[data-ub]").forEach((b) => (b.onclick = async () => { if (await confirmBox("Undo everything in this Claude update?")) mutate(() => api(`/api/batch/${b.dataset.ub}/undo`, { method: "POST" }), "Undone"); }));
  $("#scan", el).onclick = () => mutate(() => api("/api/inbox/scan", { method: "POST" }), "Inbox checked");
}

function viewSettings() {
  return `<div class="head"><h1>Settings</h1></div>
  <div class="card"><h2>Import</h2><p class="muted small">Load a case-tracker JSON file (an export, or the starter file from Claude).</p>
    <div class="row"><input type="file" id="imp-file" accept=".json,application/json" style="max-width:320px">
    <label class="row small"><input type="checkbox" id="imp-replace" style="width:auto"> Replace everything</label>
    <button class="btn primary" id="imp">Import</button></div></div>
  <div class="card"><h2>Export and backup</h2><div class="row"><a class="btn" href="/api/export">Download export (JSON)</a><button class="btn" id="bk">Back up database now</button></div>
    <p class="muted small">A backup runs automatically every night and the last 30 are kept.</p></div>
  <div class="card"><h2>Install</h2><p class="small">On PC, open this page in Edge or Chrome and use <b>Install app</b> in the address bar or menu. It then opens in its own window like a normal program.</p></div>
  <div class="card"><button class="btn danger" id="logout">Sign out</button></div>`;
}
function afterSettings(el) {
  $("#imp", el).onclick = async () => {
    const f = $("#imp-file", el).files[0]; if (!f) return toast("Pick a file first");
    const replace = $("#imp-replace", el).checked;
    if (replace && !(await confirmBox("Replace all current data with this file?"))) return;
    let data; try { data = JSON.parse(await f.text()); } catch (e) { return toast("That file isn't valid JSON"); }
    mutate(async () => { const r = await api("/api/import?replace=" + replace, { method: "POST", body: data }); toast(`Imported ${r.cases} cases, ${r.deadlines} deadlines, ${r.todos} to-dos`); });
  };
  $("#bk", el).onclick = () => mutate(() => api("/api/backup", { method: "POST" }), "Backup saved");
  $("#logout", el).onclick = async () => { await api("/api/logout", { method: "POST" }); showLogin(); };
}

// ---------- shell ----------
function showLogin() {
  $("#nav").hidden = true;
  main().innerHTML = `<div class="card login"><img src="/icon.svg" alt=""><h1>Case Tracker</h1><p class="muted">Sign in to continue.</p>
    <form id="login" class="grid"><input type="password" id="pw" placeholder="Password" autocomplete="current-password" required><button class="btn primary">Sign in</button><div id="err" class="small" style="color:var(--red)"></div></form></div>`;
  $("#pw").focus();
  $("#login").onsubmit = async (e) => {
    e.preventDefault();
    try { await api("/api/login", { method: "POST", body: { password: $("#pw").value, device: navigator.userAgent.slice(0, 60) } }); await start(); }
    catch (err) { $("#err").textContent = err.message; }
  };
}

async function render() {
  const el = main(), h = location.hash.replace(/^#\/?/, ""), [route, arg] = h.split("/");
  document.querySelectorAll("#nav a").forEach((a) => a.classList.toggle("on", a.dataset.r === (route === "case" ? "cases" : route)));
  if (!S.data) return;
  if (route === "activity") return viewActivity(el).catch((e) => toast(e.message));
  const views = {
    "": [viewToday, afterToday], cases: [viewCases, afterCases], case: [() => viewCase(+arg), (e) => afterCase(e, +arg)],
    deadlines: [viewDeadlines, (e) => ($("#add-dl", e).onclick = () => addDeadline())], todos: [viewTodos, (e) => ($("#add-todo", e).onclick = () => addTodo())],
    money: [viewMoney, () => {}], settings: [viewSettings, afterSettings],
  };
  const [v, after] = views[route] || views[""];
  el.innerHTML = v(); after(el); wire(el);
}

async function start() {
  try { await load(); } catch (e) { if (e.message !== "Signed out") main().innerHTML = `<div class="card">Couldn't load: ${esc(e.message)}</div>`; return; }
  $("#nav").hidden = false; render();
}
window.addEventListener("hashchange", () => { window.scrollTo(0, 0); render(); });
document.addEventListener("visibilitychange", async () => { if (!document.hidden && S.data) { try { await load(); render(); } catch (e) {} } });
if ("serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js").catch(() => {});
start();
