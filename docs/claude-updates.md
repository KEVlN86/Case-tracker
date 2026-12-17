# Updates from Claude

Claude can't reach the home network, so updates travel through Google Drive:

- `CaseTracker/outbox/snapshot.md` and `snapshot.json`: the current state, rewritten by the server whenever anything changes. Claude reads this before sending an update, so it knows the case names, ids and open items.
- `CaseTracker/inbox/`: Claude drops one JSON file per update here. The server picks it up within about two minutes, applies it as one batch, and moves it to `processed/` or `failed/`.

Everything Claude adds is tagged "Claude" in the app, and the whole update can be undone from **Activity**. If any single operation in a file fails, nothing from that file is applied.

## File format

```json
{
  "id": "2026-12-17-example",
  "summary": "Logged defendant's reply, response deadline 8th January",
  "ops": [
    {"op": "add_correspondence", "case": "Example v Shop Ltd", "date": "2026-12-17",
     "direction": "in", "party": "Their solicitors", "method": "Email",
     "summary": "Denied liability; invited further evidence.", "file": "reply-2026-12-17.pdf"},
    {"op": "add_deadline", "case": "Example v Shop Ltd", "date": "2027-01-08", "label": "Reply to their solicitors", "kind": "response"},
    {"op": "update_case", "case": "Example v Shop Ltd", "set": {"next_step": "Reply to their solicitors"}},
    {"op": "add_money", "case": "Example v Shop Ltd", "date": "2026-12-17", "kind": "offer received", "amount": 250, "note": "Goodwill offer"}
  ]
}
```

`case` can be the case id, its exact name, its ref or claim number, or any text that matches only one case. Dates are `YYYY-MM-DD`. Attachments go in `CaseTracker/inbox/files/` and are named in `file`.

| op | fields |
|---|---|
| `add_case` | `set` (needs `name`) |
| `update_case` | `case`, `set` (any of name, opponent, opponent_rep, ref, type, stage, est_value, offer, paid, next_step, notes, needs_check) |
| `add_deadline` | `case`, `date`, `label`, optional `time` (HH:MM), `kind` (court, limitation, response, ombudsman, other) |
| `complete_deadline` | `id` |
| `add_todo` | optional `case`, `text`, optional `due` |
| `complete_todo` | `id` |
| `add_correspondence` | `case`, `date`, `summary`, optional `direction` (in, out, note), `party`, `method`, `file` |
| `add_money` | `case`, `date`, `kind`, `amount`, optional `note` |
| `update_deadline`, `update_todo`, `update_correspondence`, `update_money` | `id`, `set` |

Money kinds: offer received, offer made, settlement agreed, payment received, fee paid, fee refunded, cost incurred.

Stages: Pre-action, Response, Issued / escalated, Mediation / negotiation, Hearing / decision, Resolved, Dropped.
