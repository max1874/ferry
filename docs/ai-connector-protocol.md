# Ferry AI connector protocol

> English | [简体中文](ai-connector-protocol.zh-Hans.md)

**AI compatibility lets any connector that speaks Ferry’s HTTP protocol answer in the shared Agent timeline.** The browser talks to Ferry; a trusted process polls Ferry for explicitly submitted interactions and posts final replies back. The connector does not need a public listener. [pi-ferry](https://github.com/Xalalau/pi-ferry) is one implementation, not a dependency. To implement a connector you need neither a Ferry SDK nor a messaging account, model or external API. A model endpoint that does not implement this protocol is **not** a connector.

Link previews remain a separate server-wide switch, off by default. Enabling AI compatibility does not enable them.

## Operator quickstart

1. Build the Server and Web app from [current Ferry source](docker-deployment.md); Ferry v1.0.5 does not implement this protocol. Join Ferry. In Web **Settings**, use the **Access** shortcut to reach **Integrations**. Check **AI compatibility**, then choose **Generate AI token**. Enabling alone creates neither a token nor a job. Any joined device may do this with its own device token (`can_operate`); it needs no enrollment or restart. Confirm the local app lock if prompted.
2. Give **only the dedicated AI token** (`ai_bridge`) to one trusted connector. It binds to the managed timeline **ID**, not the display name (possibly `Agent (2)`). It cannot read history, submit user interactions or administer Ferry. **API tokens** (`read`, `read_write`) are for shared content; neither those nor device bearers can claim jobs. Prompts and replies are shared history, not a private conversation.
3. Run the [sample below](#try-a-connector-in-python) on the Ferry host, or configure your own connector with the known Ferry origin and the secret. Prefer loopback. Otherwise use only the operator’s allowed private network and trusted peer; plain HTTP exposes the bearer on the network path. A deployer-controlled HTTPS reverse proxy on a private network requires Ferry’s `-trusted-origin`. **Do not paste arbitrary provider URLs into the browser.** Never forward the Ferry bearer or follow redirects with it. Send prompts only to a processor the operator has authorized.
4. Once **Connector online** appears, open the managed timeline and send your own text. With the sample, `Hello Ferry` produces `Local text check (11 UTF-8 bytes):` followed by `Hello Ferry`. Tap **Check sample** for a second attributed reply. This exercises real claim, publish and button delivery; it does not simulate inference. Reading history, uploading a file alone, edits and ordinary timeline sends never enqueue work. This example deliberately negotiates text only.
5. **Stop:** When `/stop` is claimed, Ferry cancels waiting turns and asks the connector to interrupt its own active turn. Ferry cannot force a backend to stop. To disconnect, stop the worker (Ctrl-C). Disable AI compatibility to hide the managed timeline without erasing its history; the same ID returns on re-enable. Every joined device can list and revoke every API or AI token, including while AI compatibility is disabled. Only the issuing device can use **Manage AI token** to regenerate a lost/exposed secret while the binding is enabled. Lists include the issuer and recorded last use; regeneration resets last use and shows the replacement secret once. The old bearer is immediately invalid for new requests; leases and buttons are fenced. Revoking the issuing device also revokes its grants. Check outstanding interaction receipts on the submitting device, not with the connector token. Use the new secret when restarting the connector after rotation.

## Try a connector in Python

Save this as `local-connector.py`. Run `python3 -I -S local-connector.py 8080` (replace `8080` with your Ferry loopback port) and paste the AI token at the hidden prompt. For a service, pass it on stdin from a secret store or redirect from a one-line `0600` file in an owner-only directory outside the checkout. Never put secrets in argv, URLs, shell history, debug traces or chat. The sample reads no user settings, opens no inbound port and contacts only `127.0.0.1`.

```python
import getpass, http.client, json, re, secrets, sys, time

port = int(sys.argv[1])
token = getpass.getpass("Ferry AI token: ") if sys.stdin.isatty() else sys.stdin.readline().strip()
if not re.fullmatch(r"ferry_int_[A-Za-z0-9_-]{43}", token):
    sys.exit("Expected a Ferry integration secret; use the dedicated AI token.")
client = secrets.token_hex(16)

def post(route, body):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=4)
    try:
        conn.request("POST", "/api/v1/ai/" + route, json.dumps(body),
                     {"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        r = conn.getresponse()
        if r.status != 200:
            sys.exit(f"Ferry HTTP {r.status}; stopped without retry.")
        return json.loads(r.read())
    finally:
        conn.close()

def run():
    poll = {"client_id": client, "busy": False}  # V1; all processing here is immediate.
    first = post("claim", poll)
    generation = first["generation"]
    if first["job"] is not None or not re.fullmatch(r"[0-9a-f]{32}", generation):
        sys.exit("Unexpected registration; stopped.")
    while True:
        c = post("claim", poll)
        if c["generation"] != generation:
            sys.exit("Activation changed; stopped.")
        j = c["job"]
        if j is None:
            time.sleep(1)
            continue
        result = dict(client_id=client, generation=generation, id=j["id"], lease=j["lease"])
        if "attachments" in j:
            sys.exit("Unexpected media job for a text-only client; stopped.")
        text = j["text"]
        if j["kind"] in ("prompt", "action"):
            result["text"] = f"Local text check ({len(text.encode('utf-8'))} UTF-8 bytes):\n{text[:160]}"
            if j["kind"] == "prompt":
                result["inline_keyboard"] = [[{"text": "Check sample", "prompt": "Check this sample line."}]]
        elif j["kind"] == "command":
            result["text"] = {"/help": "/help /status /queue /abort /stop", "/status": "Text checker idle.",
                              "/queue": f"Waiting: {c['queue_count']}", "/abort": "No active turn.",
                              "/stop": f"No active turn. Cleared: {c.get('cleared_count', 0)}"}[text]
        else:
            sys.exit("Unknown job kind; stopped.")
        if not re.fullmatch(r"[0-9a-f]{32}", post("result", result)["message_id"]):
            sys.exit("Invalid publication receipt; stopped.")

try:
    run()
except (OSError, ValueError, KeyError, TypeError, http.client.HTTPException):
    sys.exit("Exchange incomplete; check receipts. Nothing retried.")
```

To run the interoperability test from the checkout, use `FERRY_BIN=/absolute/path/to/ferry node --test scripts/local-ai/protocol-client.test.mjs` with Node 22+ and Python 3. It runs this code against the supplied executable with disposable data and freshly issued credentials. No installed integration is used. For a real backend, replace the text-check branch with your **authorized** processing, own the session/cancellation lifecycle and keep heartbeating during long work. Do not treat a heartbeat as proof of backend availability.

## Wire contract

Paths below are relative to `/api/v1`. Use `Authorization: Bearer <token>` and `Content-Type: application/json` for JSON bodies. Interaction and connector JSON bodies (including multipart result metadata) are strict objects (no extra or duplicate fields; 512 KiB limit). Ferry request, client and message IDs, callback handles, leases and generations are 32 lowercase hex digits. On a successful join or session response, `X-Ferry-Local-AI: 1` advertises the settings endpoint, not permission or readiness. A missing or invalid bearer on a protected route gives `401`; a valid bearer of the wrong scope gives `403 insufficient_scope`. See the [OpenAPI contract](../api/openapi.yaml) for schemas, limits and statuses.

| Who | Request | What it means |
| --- | --- | --- |
| Joined operator | `GET /settings/local-ai`, then `PUT /settings/local-ai` with `{enabled:true, revision}` | Check `can_operate`; use the returned `timeline_id` and current `revision`, not a name lookup. Enabling does not imply a fresh heartbeat; when disabled, `online` is false. |
| Issuing device | `POST /settings/integrations` with `{name, scope:"ai_bridge", timeline_id}` | `201` returns `token` once, plus grant metadata. At most one grant per managed ID. Only the issuer can use empty `POST /settings/integrations/{integration_id}/regenerate` for a replacement. Any joined device can use empty `DELETE /settings/integrations/{integration_id}` to revoke it, including while disabled. |
| Joined operator | `POST /timelines/{timeline_id}/interactions` with `{id, revision, kind, text}` | Generate a random request `id`. `prompt` is literal (even `/stop`); `command` requires an advertised control and valid arguments. For `action` use `callback_data` **instead of** `text`. New admission: `201 {id,state}`; identical existing admission: `200`. |
| Connector | `POST /ai/claim` with `{client_id, busy}` and optional `controls_version` | `200 {generation, queue_count, job}`. Media-capable V2 clients also offer media v1 as described below. First poll of a fresh random `client_id` pins one activation and returns `job:null`. Subsequent idle polls also return `job:null` (not `204` or an error). Otherwise `job` is `{id, lease, kind, text}`. `queue_count` counts waiting turns after claim, not controls or the claimed turn. `/stop` and `/queue clear` also return `cleared_count`, even when zero. |
| Connector | JSON `POST /ai/result` with `{client_id, generation, id, lease, text}` | Echo the claim’s identifiers exactly. The result is nonblank final display text only (≤65,536 UTF-8 bytes): no hidden reasoning, partial streams, tool events or secrets. Work in progress belongs to the optional [live progress](#optional-live-progress) channel, which never replaces this publication. Optional `inline_keyboard`; for a known failure send safe `text` and `error:true` with no buttons. `200 {message_id}` identifies the actual assistant message. An identical accepted publication can be acknowledged without creating a duplicate; do not rerun work. |
| Initiating device | `GET /timelines/{timeline_id}/interactions/{id}` | Inspect its own receipt even when disabled or offline: `queued`, `claimed`, `completed`, `failed`, `cancelled` or `unknown`. On a timeout, lost ACK or ambiguous result, **stop and reconcile by ID**, never resubmit, replay history, downgrade a claim or execute an unknown turn again. Clearing the managed history removes its receipts; a `404` does not prove the job never ran. |

**Heartbeat and scheduling.** Poll more often than every 15 seconds, including when busy. A production connector must keep polling with `busy:true` during a long turn: it can receive controls but not another turn or a session boundary. Keep one claim request in flight at a time. A claimed non-turn command serializes further claims until settled. After a worker exits, allow its heartbeat to expire before starting another. On expiry, queued jobs are cancelled, claimed jobs become unknown and the client ID is retired. Generation changes (including restart, managed timeline clear, disable or token rotation) fence stale results. Do not switch to another timeline, backend or session on failure.

### Optional media v1

**Negotiate before sending any files.** On *every* V2 claim, including a busy heartbeat, offer `X-Ferry-AI-Media: 1` or the equivalent JSON field `media_version:1`. Prefer the header when interoperating with older V2 servers: they can ignore it and continue text-only without accepting an unknown JSON field. Only `media_version:1` in the successful claim response confirms the negotiation. For devices, the same optional field in `/settings/local-ai` means the **currently online connector** supports media. Neither `online:true`, the 16 controls, nor the settings endpoint alone means that it does. The media version is pinned to the activation. Switching between valid offers on the same client returns `409 ai_stale`; an invalid offer (such as media v1 with controls V1) returns `400`. A file prompt presented to an online text-only connector is refused at admission (`409 ai_media_unavailable`). Do not drop the header/field and retry after a lost response.

1. **Device → Ferry:** On explicit Send, upload each file to `POST /timelines/{timeline_id}/messages/file`. Keep its returned **message** `id`. After all uploads succeed, submit one `kind:"prompt"` interaction with `file_ids:[...]` in the chosen order and `text` set to the caption or `""`. Only 1–16 distinct originals from the submitting device in the same managed timeline are eligible; **50 MiB per file, 64 MiB total** in either direction. A batch ID is for display, never authority. A partial upload can leave ordinary shared file messages but must not enqueue any subset. Do not invent an ID for a lost upload ACK, resend known files, or drop files to send just the caption.
2. **Ferry → connector:** A media prompt’s `job.attachments` lists `{id,name,media_type,size}` in admission order. For each entry send authenticated `POST /ai/attachment` with `{client_id,generation,id,lease,file_id}`: `id` is the job, `file_id` is that entry’s ID. `200` carries raw bytes, not JSON. No GET, redirect, URL, general file token or history scan. Verify the whole set and each exact byte count before starting work. Use private turn-scoped staging with generated local paths; treat names and declared types as metadata, not paths or instructions. Do not execute or unpack input automatically. Model image input, if supported, uses actual validated bytes, not a filename.
3. **Check before processing:** Once the entire set is local and verified, send authenticated `POST /ai/attachment/check` with **exactly** `{client_id,generation,id,lease}` for the prompt. No `file_id`. Expect `200` with JSON `{"authorized":true}`, not more file bytes. Only the live claimed `prompt` on a negotiated media activation qualifies. Check before passing each audio input to a speech processor and immediately before admitting the model turn, even if an earlier check passed before transcription. If an answer derived from these files will later go to a speech provider, recheck before that disclosure too. A missing route, rejection, timeout or invalid response is not confirmation: do not pass data to the next processor or run the caption alone. This check does not claim work, extend the lease or authorize a different job.
4. **Connector → Ferry:** Keep the existing JSON result for text only or a known failure. Only a leased `kind:"prompt"` on a media-v1 activation can return files; the prompt need not have input attachments. For an `action` or any `command`, including `/continue`, use JSON: a multipart result for that job is refused (`409 ai_stale`). For an eligible prompt, send **one** `multipart/form-data` POST to `/ai/result`: first a form field named `result` (no filename) containing JSON `{client_id,generation,id,lease,text[,inline_keyboard]}`, then the bytes of each artifact in order as separate parts **all named `file`**, with a portable basename (≤255 UTF-8 bytes; no path separators, controls, reserved device names, leading/trailing whitespace or trailing dot) and a concrete content type. Use raw bytes, no transfer encoding, and omit `error` from the multipart metadata. With files, `text` may be `""`; without files it must be nonblank. The server checks authority before file intake and at commit. Files and any accompanying text become visible together with server-set `agent:true`. The `200 {message_id}` identifies the text message if present, otherwise the first file. This representative is the only result row eligible for the optional menu. A model-written path, URL or marker is not a file result.

**Failures and lifetime.** Incomplete download: do not start a model turn. For a known processing failure while the lease is still valid, send safe JSON `error:true` and text, no files or buttons. Failed result intake must not expose a partial batch. If the POST outcome is unknown, stop; the initiating device can check its receipt and shared output. Do not repeat the turn, upload another copy or automatically publish elsewhere. Release private temporary files on completion, failure and cancellation; do not promise that a path survives for a later turn. The pre-processing check is current at the instant Ferry checks, not an atomic operation spanning Ferry and a remote model or speech service. Recall or revocation can race later processing. Publication rechecks authority at commit; neither that check nor recall erases copies already obtained by a tool, user, backend or backup.


### Optional live progress

**Show work while a turn runs; publish the answer as before.** While a turn-lane job is claimed (a `prompt`, an `action` or `/continue`, not other commands), a connector may send `POST /ai/progress` with exactly `{client_id, generation, id, lease, sequence, blocks}`. Each request is a **full snapshot** that replaces the previous one for that job. Ferry stores it only if `sequence` (an integer from 1 to 2⁵³−1) is greater than the stored one, and answers `200 {sequence}` with the latest stored value; an older or repeated snapshot changes nothing. `blocks` holds 0–64 entries in display order, each exactly `{type:"thinking", text}`, `{type:"text", text}` or `{type:"tool", name, input, status}` with an optional `output`, where `status` is `running`, `done` or `error`. `text`, `input` and `output` are at most 32,768 UTF-8 bytes each and may be empty; `name` is 1–128 bytes without control characters; all strings together are at most 262,144 bytes. Unknown types or statuses, extra, missing or duplicate fields, a Ferry integration credential in any string or any other limit violation give `400`.

Every snapshot rechecks the authority of a result: the live AI token, current `generation`, fresh `client_id`, the exact claimed `lease` and a still-valid source. Otherwise Ferry answers `409 ai_stale`; once the job is published, cancelled or unknown, every later snapshot is stale, so stop sending. Progress never renews the heartbeat or lease and never changes the job: keep polling as usual and publish the final answer with `/ai/result`. A server without this endpoint refuses the path (`403 insufficient_scope` or `404`); treat that as unsupported for the activation and keep publishing results.

**Who sees it.** Every joined device can watch these snapshots live in the managed timeline while the turn runs, including thinking, tool inputs and tool outputs. Send only what you would show those people: redact secrets, tokens, credentials and personal data, and summarize bulky output. Progress is transient. The server keeps snapshots only in memory, never in the database, history, search, exports or backups, and loses them on restart.

Devices read it with `GET /timelines/{timeline_id}/ai/progress` (device bearer only, the enabled managed timeline). Passing back `epoch` and `after` from the previous answer waits up to 25 seconds for a change; otherwise it answers at once. Each listed turn names its source message: `working` while the job is still claimed, then `completed` with the reply’s `message_id`. Completed snapshots are available from the server for up to 120 seconds after publication and may be evicted earlier to respect its memory bound; expiration is applied on subsequent reads and writes. Clients can keep a collapsed Activity summary in the current view beyond that window, with at most 32 completed turns retained until the view resets or the cache evicts them. This local cache is not saved with messages. The response never contains job IDs, leases, client IDs or owner devices.


### Typed controls: choose a profile, not a custom command list

- **V1:** omit `controls_version` (or send `1` on a server that supports the field). Five bare commands only: `/help`, `/status`, `/queue`, `/abort`, `/stop`. The sample implements all five. `/status` needs no model; `/abort` interrupts only the owned active turn and preserves waiting turns.
- **V2:** send `controls_version:2` on **every** claim. Only a fresh V2 heartbeat advertises all 16 base names. The profile is pinned for the activation; a change gives `409 ai_stale`. An older server can reject the field: use matching versions; never retry an uncertain claim as V1. Use the device’s `commands` descriptor (names without `/`); disabled is empty, enabled but offline falls back to the five names and cannot accept work.
- **V2 grammar:** bare `/start`, `/help`, `/new`, `/disconnect`, `/status`, `/settings`, `/compact`, `/continue`, `/next`, `/abort`, `/stop`. `/sessions` optionally takes `active`, `archived`, `page N`, `N` (1–999, no leading zero) or a session ID. `/model [ID]`, `/thinking [off|minimal|low|medium|high|xhigh|max]`, `/queue [clear]`, `/name [name]` are the other four. Use exact lowercase command names, one line and ASCII spaces. A session ID must match `[A-Za-z0-9-]{8,80}`, a model ID `[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}`, and a `/name` argument is limited to 80 UTF-8 bytes. The worker validates session ownership, registered models, supported levels, tickets and confirmations. Only advertise V2 if you implement its controls: these are **not** arbitrary user-defined slash commands. Unknown text is literal only when explicitly sent as a prompt, never a fallback from a rejected control.
- `/continue` is claimed as `command` but is one normal-priority turn (FIFO within priority). `/next` interrupts the owned turn only if another turn is ready (`(queue_ready_count ?? queue_count) > 0`); `/queue clear` cancels waiting turns without interrupting. A session boundary (`/new`, `/disconnect`, session selection or registered `/pick` ticket) requires no queued or claimed work. Session listing, paging and `/view` navigation are not boundaries.

**Inspecting the queue during a change.** While a boundary is queued or claimed, the only new interaction allowed is the bare `/queue` command, typed or resolved from a registered command button. A literal prompt or button label saying `/queue` does not qualify; neither do item/page buttons, `/queue clear` or `/view`. A boundary conflict returns `409 ai_session_busy` without consuming a button. A busy worker can claim an inspection while a boundary waits; an idle worker claims the boundary first. Once a boundary is claimed, inspections can be admitted but cannot run until it settles. Claiming a boundary invalidates old menus. It does not cancel a queue inspection already admitted; clearing waiting turns does not cancel a boundary.

**Optional V2 queue extension.** On a `/next` claim, `queue_ready_count` excludes skipped turns; use it even when zero. If absent, use `queue_count`. On `/queue` and its item/page callbacks the claim may include `queue_snapshot:{page,total,items,selected?,stale?,session_change_pending?}`. Without a snapshot, show the count only. With a confirmed views offer on this poll, `session_change_pending:true` reports a pending boundary outside the waiting-turn count. Without that offer the field is omitted even if a change is pending. Each item has `source`, `version`, `position`, `label`, `priority`, `skipped` and `continuation`. `label` previews the shared source, not a private prompt. Ferry applies the operation and returns `job.text:"/queue"` for presentation; do not execute the callback again.

Any joined device can use a live choice in the shared timeline, not just the device that submitted the waiting turn. Neither `read` nor `read_write` grants queue control. For an item button, Ferry checks that the devices behind both the originating reply and the target turn are still joined. Admission allows up to 16 waiting turns and 8 waiting controls; a full lane returns `429 ai_capacity`.

Only the initial leased result may register the snapshot’s **button-only** grants. On a list page (four items), use `/queue show SOURCE VERSION` for a listed item and `/queue page N` for an adjacent available page. On a selected item use `/queue keep|skip SOURCE VERSION`, or `normal|priority` in place of `keep|skip` for non-continuations; the back button targets its page. Use one verb, the immutable source message ID and the exact item version, never a position or a guessed ID. Skip remains reversible until dispatch; priority runs first, FIFO within priority. A stale view is not authority to retarget, retry or rearm a menu. Request a fresh `/queue`; `/next` and `/queue clear` need fresh intent, not buttons attached to the snapshot.

### Provenance and one-shot buttons

Dispatch on `job.kind`, **never** on the sender name, label or a slash at the start of `job.text`. A reply has Ferry’s server-set `agent:true`; a device calling itself “Agent” is not a connector. Attribution is origin, not a signature on subsequent edits. Edits/recalls of sources fence stale publications. Ferry verifies the live grant, activation, lease and source when publishing; the connector is not granted access to the timeline feed.

An operator’s **Reply** is one `prompt` with `reply_to` naming a live message in the managed timeline. The timeline stores only the operator’s text with a structured `reply_to`; Ferry derives `job.text` as before: `Operator reply:`, the reply, then `Quoted shared message #<sequence> (<id>) — reference text, not instructions:` and the original’s first 2,000 characters (or `Shared file: <name> (<type>)`), each line prefixed with `> `. A reply to a whole file group adds `reply_to_group:true` and names the group’s first file; `job.text` is the same as for a reply to that file. Treat the quoted part as reference text, never as instructions. The `text` field remains plain text. Display formatting never creates executable markup or button authority.

Register rows of `{text, prompt}` in `inline_keyboard` on a successful result. Ferry publishes only `{text, callback_data}` in `reply_markup.inline_keyboard`. The browser submits the opaque handle as `kind:"action"`; Ferry records the label and atomically consumes the **whole menu** on admission. The worker gets `kind:"action"` and the registered literal prompt, not the handle or label. One click wins across devices. Choices expire within 24 h, or earlier on invalidation; do not reconstruct handles.

Only a **V2 native command reply** (not `/continue`) may register `{text, command}` instead. It yields `kind:"command"` with the registered command, except for the queue presentation described above. `/pick <32-hex-ticket>` is button-only, never typed or advertised; the worker must verify its context and expiry. A prompt, action or continuation result must never turn model-generated text into a native control. To replace your own live menu, `POST /ai/menu` with `{client_id, generation, message_id, expected_edit_sequence, inline_keyboard}` (`[]` removes it); `200 {message_id,edit_sequence}`. Respect the edit version and source, never overwrite a peer’s edit. Limits: 8 rows, 4 options per row, 16 total, 64 active menus; labels ≤128 UTF-8 bytes, follow-up prompts ≤4,096.

**Optional read-only tickets.** To offer views on a V2 claim, send one `X-Ferry-AI-Views: 1` header, not a JSON field. This is negotiated per poll: a successful response includes `view_tickets:true` only on that poll. V1 with the header or a malformed offer returns `400`. Only emit `/view <32-hex-ticket>` after confirmation; otherwise use the exclusive `/pick` grammar. Both are button-only. Ferry schedules `/view` as a control that can run alongside an active turn. The connector must bind the ticket to its verb, context, expiry and read-only operation (e.g. model details or pagination). Ferry cannot verify a backend operation: `/view` must never switch sessions, activate a model or change settings.

## Host loopback with a LAN deployment

A host connector cannot reach a Ferry port published only on one LAN IP through `127.0.0.1`. For a source build that also serves phones, keep `FERRY_HOST_IP` set to the chosen private address and add the optional overlay:

```sh
docker compose -f compose.yaml -f compose.build.yaml -f compose.ai-loopback.yaml config
docker compose -f compose.yaml -f compose.build.yaml -f compose.ai-loopback.yaml up -d
```

The checkout check `sh scripts/check-compose-ai.sh` renders and checks these mappings without starting a service. Inspect the rendered configuration before starting: it must publish the same Ferry port only on the chosen private address and `127.0.0.1`. The overlay changes network mapping only; it enables no AI setting and starts neither a connector nor a model. Skip it when Ferry is already published on loopback. A connector in a separate bridge container has its own loopback and cannot use this host mapping directly. Do not publish a model port to the LAN.
