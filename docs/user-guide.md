# Ferry user guide

[简体中文](user-guide.zh-Hans.md) · [Quick start](../README.md) · [What’s new in pictures](whats-new.md)

For the latest stable release, follow the [v1.0.5 install and upgrade instructions](releases/1.0.5.md). Its Compose bundle runs the pinned `ghcr.io/max1874/ferry:1.0.5` image. This guide also covers unreleased changes in the current source, including named timelines, file queues and conversation export.

## Update and back up

Before upgrading, record the current commit (`git rev-parse HEAD`) or release image. Keep the same `.env`, Compose project name, overrides and `ferry-data` volume. **Stop writes and back up the entire volume before the new server first opens it.** A conversation export or ZIP does not include the database or device credentials and cannot restore the server. Run the following **in the existing deployment directory** (checkout or unpacked bundle), with a fresh, private backup filename:

```sh
docker compose stop ferry
scripts/ferry-data.sh backup ../ferry-before-upgrade.tar.gz
```

Continue only after the backup succeeds. On first startup the timeline-aware server migrates the existing database in place. When upgrading to on-demand history, it also builds the history and favorite indexes once; allow time for this on a large archive. The old history and attachments become **Default**; it keeps the archive ID and revision, so existing folder-export receipts still match. Named timelines get their own export identities, not separate databases or device logins. One data-directory backup covers them all.

**Switching from the release bundle to source?** After the backup succeeds, run `docker compose down` in the bundle directory (**never `-v`**). In the source checkout, set `COMPOSE_PROJECT_NAME` to the original project name and carry over the volume and LAN settings, not the bundle’s image override. Upgrade the server before the apps.

**Choose the source revision before building.** The official repository is [max1874/ferry](https://github.com/max1874/ferry). Use `git pull --ff-only` if updating a branch that already contains the changes you want. Before merge, reviewers must check out the PR revision, not `main`. In that checkout, compare `HEAD` with the intended commit and check that the `ferry` service’s build context points to this directory and `/data` uses the expected volume:

```sh
git remote -v
git rev-parse HEAD
docker compose config
```

Once the revision, build context and volume match, build and start the service:

```sh
docker compose up -d --build
docker compose logs --tail=50 ferry
```

- **Rolling back? Never run an older server against a migrated database.** Stop the upgraded service with `docker compose stop ferry` **before** restoring, so the helper won't restart it on the restored data. Run `scripts/ferry-data.sh restore ../ferry-before-upgrade.tar.gz ../safety-before-restore.tar.gz` against the same volume. It validates the pre-upgrade backup, saves the current volume to a new safety backup and replaces the volume. Only after a successful restore, start the matching pre-upgrade checkout/image. The restored service will not contain changes made since the backup.
- **Not using Compose?** Stop Ferry and back up the entire `-data-dir` (database, any SQLite sidecar files, and blobs together). To roll back, stop the upgraded server, set its directory aside and restore the stopped-server backup before starting the matching older binary. Don’t copy a live `.db` or merge two data directories.
- **Missing features?** An image name alone does not identify the source. Check the revision and build context above, then rebuild from that checkout. `docker compose pull` does not update source. If the previous history seems missing after a move, open **Default** first. If it’s empty too, check the Compose project and volume name before writing anything.

## Network and access

- Loopback (`127.0.0.1`) is local to each device. For a phone, set `FERRY_HOST_IP` in `.env` to the server’s private IP, then recreate the service. If the LAN URL won’t open, check Wi-Fi isolation, firewall and `FERRY_PORT` (default `42817`).
- If the container has several networks, set `FERRY_LISTEN_HOST=0.0.0.0` **inside** it; keep host publication private. For a private TLS proxy, set `FERRY_TRUSTED_ORIGIN`, preserve `Host` and allow **512 MiB plus multipart overhead**. [Network options](docker-deployment.md#listen-address-options).

In the Web app under **Settings → Authentication**, the two password controls work independently:

- **Local app lock** controls opening Ferry on this installation. Its single field is empty when no password is set. Once set, the same field shows the fixed `********` placeholder with **Remove** beside it. To change the password, enter the replacement, then enter the current password in that same field. Removing the lock also requires the current password. Cancel keeps the existing lock. It does not encrypt files or exports; on the Web, clearing site data for that origin removes it.
- **Shared access password** controls only new joins. Its single field shows `********` when a password is set, not the actual password. Leaving it empty changes nothing. Choose **Remove** and confirm to allow new devices to join without a password. Devices already joined stay connected until revoked under **Devices**. They can edit, star or recall shared items, not copies already saved elsewhere.

## Connect an integration (Web, current source)

On a joined device, open **Settings → Integrations → Manage API tokens**. Create an **API token** for each tool, name it and choose **Read only** or **Read and write**. There is no default token. Existing API tokens keep their values and permissions. Only the issuing device can manage them; text, files and edits are attributed to that device, not the token name. To connect an AI worker instead of a tool for shared files and history, use the [dedicated AI token](#ai-compatibility).

| Scope | What the tool can do in Default and named timelines |
| --- | --- |
| Read only (`read`, default) | List timelines and view their details, read and search messages, read the export manifest and download original files directly. |
| Read and write (`read_write`) | All of `read`, plus send text or files, edit text, add or remove shared favorites, and recall individual messages. |

Copy the token when you create or regenerate it. Later the list shows its name, scope and last four characters, never the full token. If a local app lock is configured, the Web app asks for the local password again before showing the new secret. No local password is required otherwise. Store the secret in your tool’s secret store and send it in the `Authorization: Bearer <integration-token>` header, never in a URL.

If you lose the secret, **regenerate** it and update the tool: the old value stops working immediately for new requests. Revoke the token when you stop using the tool. Tokens survive an ordinary server restart; revoking the owning device invalidates all API and AI tokens it issued. Neither scope can manage devices, settings, tokens or timelines, access the device session, issue download tickets, check ticket status or request link previews. See the [API contract](../api/openapi.yaml) for the permitted routes.

<a id="local-ai"></a>

## AI compatibility

**Optional, Web and Server, unreleased; off by default.** Choose any connector implementing the [Ferry wire protocol](ai-connector-protocol.md). When you submit a prompt, command or reply choice, your browser sends it to Ferry. The connector claims the input from Ferry and returns its result. Before giving it a token, check where it sends data, what it logs or retains, and whether you trust its backend. Ferry does not choose the model or guarantee local processing.

The managed timeline is shared history: joined peers and tools with `read` or `read_write` can read prompts and replies, even if they cannot operate AI. Do not send secrets. If upgrading from a server without this feature, [back up the stopped data volume](#update-and-back-up) before the upgrade; the database changes even if you leave AI off.

1. On a joined device allowed by your [deployment’s device policy](docker-deployment.md), open **Settings → Integrations** and check **AI compatibility**. This enables the shared managed timeline. Ferry binds by immutable timeline ID, never by name: if you already have an `Agent` timeline, it remains ordinary and the new one may be called `Agent (2)`. It does not issue a token or start a model. No device ID, environment change or server restart is needed.
2. Select **Generate AI token**. If a local app lock is set, confirm with the local password. Copy the secret now; it is shown only on issuance or regeneration. The managed timeline can have only one **AI token** (`ai_bridge`). If one already exists, do not issue another. Only the issuing device can replace or revoke it via **Manage AI token**. Neither a device token nor a `read`/`read_write` API token can claim work.
3. Supply the AI token only to your chosen connector using its private credential storage. Keep it out of command lines, chat, URLs and logs. The connector can claim explicit submissions, fetch only the files admitted to a live media prompt, publish results for its leases and update its own menus. It cannot use the token to browse history or download other files, submit work as a device, register arbitrary endpoints or add unnegotiated commands.

Once the connector is online, open the managed timeline and send a prompt. **Commands** follows the negotiated version; choosing a command fills the draft, and **Send** submits it. **Send as text** submits an unrecognized slash draft as a literal prompt, not a control. In ordinary timelines slash text stays shared text. An online heartbeat is not proof that the backend can answer.

To reply to a **visible shared text message**, open its menu and choose **Quote in reply**. Review the excerpt (up to 2,000 characters), write your reply and press Send. Web submits **your own reply** and a separately labelled **reference excerpt** in one literal text prompt, even if your reply starts with `/`. The message ID in the label is not permission to fetch it: Ferry does not look up the quote or certify that the original was unedited at Send. If the source changes or is no longer available in this tab before Send, choose **Quote in reply** again or remove the quote. Editing or recalling the original later does not erase an already submitted quote. Remove the quote to attach files instead.

In the managed Web timeline, Search and Favorites, an Agent text reply can display headings, lists, block quotes, emphasis and code. This affects presentation only: copying, editing and exporting use the stored text, including punctuation. There is no HTML execution, embedded image or link preview in an answer. A heading, block quote or button-like string in the text is not a control or proof of origin.

### Send files to the connector

In the managed timeline, choose the files, add an optional instruction and press **Send**. With an online media-capable connector, one Send means **one turn** with all its files in the selected order. For example, select two photos and type “Compare these”; to ask about them separately, use two Sends. A file without a caption is valid. The limits per input or output set are **1–16 files, 50 MiB per file and 64 MiB combined** (not the 512 MiB ordinary upload limit). A text-only connector cannot take this set: do not send the caption alone as a substitute.

- The files you upload are shared messages **before** the turn is admitted. If a transfer stops, read the confirmed count. After a definite rejection, review the draft; Send resumes from the acknowledged files, not from the beginning. If an **upload** outcome is unknown, check the timeline: no turn was submitted, and the set cannot simply be resent. Discarding the file draft does not recall uploaded files. If the **turn submission** outcome is unknown instead, use **Check receipt**, not another Send.
- The connector receives the actual originals, not access to surrounding history. Files and an optional explanation returned together appear as **Agent** output in the timeline; download them as usual. A filename printed in an answer is not an attachment. After the complete download, the connector [checks that the files are still authorized](ai-connector-protocol.md#optional-media-v1) before speech or model processing, and checks again after transcription before starting the model. A refused or uncertain check stops dispatch. It does not take bytes back from a processor that already received them. An incomplete result upload must not leave part of a reply visible.

### Example: use the Pi Web session you have open

Use a matching [pi-ferry installation](https://github.com/xalalau/pi-ferry#connect-your-running-pi-web) in the intended **Pi Web** profile. In a regular session, run `/ferry-connect`, enter the Ferry origin reachable from Pi Web, review the sharing warning and give it the **path** to your private AI token file, not the token value. This deliberately selects and shares that session: its tools, previous context and configured provider remain available. It is not the isolated text worker below. Only share with people you trust to operate those tools and see the answers. From Ferry, choose **Open Agent**; send `/status` to inspect the selection, then an actual prompt to test the model.

With media negotiated, Pi gets private paths to the ordered originals for this turn. An eligible raster image can also be supplied as native image input to an image-capable model. A file path does not imply vision, transcription or speech synthesis. [Pi’s optional speech settings](https://github.com/xalalau/pi-ferry/blob/main/docs/ferry-voice.md) require a trusted provider registered for the selected session; transcription and voice replies are off by default. For output, ask Pi to create a file in the turn’s output directory and call `ferry_attach`; the tool records the bytes for this Ferry reply, not a destination for unrelated Pi activity. Turn-local paths are temporary; retain needed output by downloading it from Ferry. `/disconnect` in Ferry detaches the selected session when the queue is idle; `/ferry-disconnect` in Pi Web stops the receiver. A restart does not republish a session. Neither `/abort` nor `/stop` can interrupt someone else’s Pi Web or Telegram turn. If another writer is busy, wait; `/stop` would discard waiting Ferry turns without stopping that writer.

The live `/model` picker browses models available from the selected provider, not arbitrary endpoints; activation requires an idle session and an empty queue. `/status` reports the selected session, not private Telegram status lines. For remote users `/name` changes the Pi conversation name, not the Ferry timeline. Use native `/compact` locally in Pi Web while idle rather than expecting the standalone worker’s compaction flow in a shared session.

Template sharing is off by default. To share a loaded Pi prompt template, the local session owner must separately approve its **name and full text** in `/ferry-share templates` in Pi Web. With the selected session idle and its queue empty, choose `/start` → **Prompt templates** in Ferry, review the text and choose **Run** to submit it as a literal prompt. No arguments, arbitrary slash execution or tool approvals. Reviewing a template already exposes its text on the shared timeline; disabling sharing does not retract it.

### Inspect waiting turns

Send `/queue` in the managed timeline. With a V2 connector that displays Ferry’s queue snapshot, the reply lists up to **four waiting turns per page** (16 total), not the active turn or control commands. A row previews its shared source message. If it came from a reply button, you see the button’s label, not its private follow-up. V1 still reports only a count; no snapshot means no item buttons.

Select a row to inspect just that turn. **Skip** marks it to be cancelled without execution when it reaches dispatch; **Keep** removes the mark while it is still waiting. **Priority** puts a turn before normal turns, and **Normal** returns it to that group. Within each group the original arrival order is preserved. A queued `/continue` can be kept or skipped, but not prioritized. None of these choices rewrites the prompt or steers the active turn.

Use the offered buttons, not a typed item or page command. Ferry checks the shared source ID and queue version, not the row number. If the queue changed, open `/queue` again rather than applying an old button to a different row. To cancel **all** waiting turns, send `/queue clear` as a fresh V2 command. `/next` only requests an interruption if a non-skipped turn is ready; skipped rows alone are not enough.

### Example: standalone pi-ferry

This example is text-only. For this connector, save just the token on one line in a private file outside the checkout, e.g. `$HOME/.ferry-pi-private/bridge.token`. Use an owner-only directory (`0700`) and a regular file (`0600` or `0400`) owned by the account running pi-ferry. Use an absolute path without symlinks.

**Try the local fixture first.** Use a Ferry Server/Web revision with V2 controls and a matching [pi-ferry checkout](https://github.com/xalalau/pi-ferry) on the host. No Telegram account, bot, Pi TUI or existing Pi Web session is needed. From the checkout root with Node ≥22.19.0, run `npm ci --ignore-scripts --no-audit --no-fund` if its locked dependencies aren't installed. Start `node ferry/test/model-fixture.mjs` in one terminal. This disposable test service prints its own loopback origin and returns canned answers; it does not load model weights. In another terminal in the same checkout, start one foreground connector (replace `PORT` with the printed port and use your actual Ferry port and token-file path):

```sh
env -i PATH="$PATH" node ferry/connect.mjs --ferry-origin http://127.0.0.1:42817 \
  --token-file "$HOME/.ferry-pi-private/bridge.token" \
  --model-origin http://127.0.0.1:PORT --model-id fixture
```

In the authorized browser, wait for **Connector online**, open **Commands**, choose `/start` and press **Send** to see the panel. Selecting a command only fills the draft. `/status` checks the session without calling the model; a short prompt tests the model path. With the fixture, try `Hello`, then choose **Shorter**. Stop both processes with Ctrl-C when done. Standalone pi-ferry uses tool-free, in-memory Pi sessions for this run only. It does not list or attach to personal Pi Web sessions and has no cloud fallback.

For real inference, replace the fixture origin and ID with those of an already running local OpenAI-compatible streaming service. pi-ferry requires both origins to be literal `http://127.0.0.1:PORT` on different ports. Register only models served at that origin: repeat `--model-id` for 1–16 unique IDs (first is default). Use `--reasoning-model-id` only for a registered ID whose backend supports reasoning effort. pi-ferry neither discovers nor downloads models. Choose a trusted local service: a loopback address does not prevent that service from forwarding input.

**Commands in this example.** V1 offers only `/help`, `/status`, `/queue`, `/abort` and `/stop`, without arguments; start with `/help` on that version. The 16 base commands below require a fresh V2 heartbeat. A V2 connector needs a server that accepts its version; it must not retry an uncertain claim as V1.

| V2 controls | How standalone pi-ferry handles them |
| --- | --- |
| `/start`, `/help`, `/status` | Open the panel, list commands, or inspect the selected session without inference. |
| `/sessions`, `/new`, `/disconnect` | List this connector’s sessions with `/sessions active` or `/sessions archived`. Use `/sessions page N` to page through the list, then `/sessions N` or `/sessions ID` to select (numbers 1–999). Confirm `/new` to start a fresh session. Disconnect detaches without deleting the conversation during this run. |
| `/model`, `/thinking`, `/settings`, `/name` | Use `/model ID` or choose a registered model. `/thinking` shows the levels available for that model (e.g. `/thinking low` if supported). `/settings` takes no arguments; use its buttons. `/name Sample` renames the Pi session, not the Ferry timeline (up to 80 UTF-8 bytes). Names, labels and panel text are shared; do not use personal data. |
| `/compact`, `/continue` | Confirm compaction to summarize eligible context using the local model. `/continue` queues one normal-priority model turn; it does not interrupt the active turn. |
| `/queue`, `/next`, `/abort`, `/stop` | `/queue` shows waiting turns; `/queue clear` cancels just those turns. `/next` interrupts the connector’s own active turn only if a non-skipped turn is ready. `/abort` interrupts that active turn and keeps the queue; `/stop` also clears waiting turns. None stops the model service. |

### Receipts, recovery and disabling a connector

Once Ferry acknowledges a submission, or you confirm it with **Check receipt** after a lost acknowledgement, this tab remembers its ID. **Check last receipt** reads that ID’s state without resending. Use **Receipt to follow** to select one of this tab’s last four admissions. Locking, disconnecting or switching timelines clears this in-memory list. **Working** means Ferry leased it, not that a model is generating text. Only the selected queued or working turn is checked automatically, for a bounded time while the chat is visible. After checks pause or the receipt becomes unavailable, you can check that same ID manually (**Check this receipt** for an older turn). Unavailable does not mean the turn failed. This view does not stream tools or reasoning, find another device’s jobs, or send anything again. A submission that lost its acknowledgement has a separate **Check receipt** control.

**If Ferry reports `409 ai_session_busy`**, nothing was submitted and no choice was consumed. Creating, selecting or detaching a session, or using a button with a private selection ticket, requires all prior work to settle. Once such an operation is queued or claimed, Ferry refuses even new control commands until it settles. You can still read history and check receipts for earlier submissions. Reopen the menu if needed: claiming such an operation invalidates earlier buttons. Model-generated buttons can only send follow-up prompts, even when their text looks like a command.

Uploading a file alone, editing text or opening Search, Favorites or Export does not submit that content to the connector. If the connector is offline, keep your draft. If delivery is uncertain, use **Check receipt**, not a second Send. After a restart, a clear, or turning AI off and on, check outstanding receipts before starting a fresh connector activation. Ferry does not replay timeline history.

**To stop using AI**, uncheck **AI compatibility** and disconnect the connector. If the token is no longer needed, revoke it on the issuing device. Only the managed timeline disappears from the timeline list and selector, and its Open button is hidden in **Settings → Integrations**. Disabling does not delete history or change who can read it by timeline ID. Re-enable AI to see the same timeline and history again.

To erase its Ferry history instead, use **Clear history** and [confirm the timeline and count](#work-in-a-shared-timeline-web). Recall and clear do not erase data already received by the connector or its backend, or any exports or backups. For a binary downgrade, disconnect first and [restore the matching pre-upgrade backup](#update-and-back-up), never open the migrated database with the older binary.

## Navigate the Web app

At the top of **Settings**, choose **Profile** for your avatar and theme, **Timeline** for previews and keyboard behavior, or **Access** for passwords and tokens. These shortcuts move within the same page; you can also scroll or use your browser’s Find command. The local app lock affects only this browser. The shared password determines how new devices join the server.

**Collapse sidebar** sits to the right of your profile name. In the compact sidebar, **Expand sidebar** takes the avatar’s place. To open your profile from there, expand first and select your avatar, or choose **Settings → Local profile** without expanding.

The same six destinations are available either way: **Timeline**, **Search**, **Favorites**, **Export**, **Devices** and **Settings**. On desktop, reopening Ferry in the same browser restores your sidebar choice. At a window width of **640 px or less**, the icons remain available and expanding them opens a temporary panel over the page. Choose a destination, tap outside the panel or press Esc to close it. The desktop setting does not change.

In either layout, a gap separates **Settings** from the server status below it. For the [server notice](images/features/server-notice.png), hover over **Local**, focus it with the keyboard, or tap it. When the sidebar is compact, use the server icon instead. In ordinary timelines, “Your data stays on this Ferry server.” appears as a tooltip, not a permanent footnote. In the managed AI timeline, history is stored on Ferry but submitted inputs are processed by your chosen connector.

## Work in a shared timeline (Web)

With the sidebar expanded, use the dropdown below your avatar to switch timelines. The list-and-pencil button beside it opens **Manage timelines**. In the compact sidebar, the layers icon below **Expand sidebar** opens the same manager, with the timeline dropdown at the top. Choosing another timeline opens it directly.

In browsers that support customizable selects (`base-select`), the [open list follows Ferry’s theme](images/features/timeline-picker.png) and scrolls when needed. If a long name ends in an ellipsis when closed, open the list to read the full name across multiple lines. Other browsers use the system picker. Both keep the browser’s keyboard controls, including selection by typing the start of a name.

In the manager, choose **Add timeline**, enter a name and select **Add and open**. To change the current timeline’s name, choose **Rename timeline**. Renaming keeps its address, history, files and your unsent draft. Names must be distinct regardless of case and fit in 1–64 UTF-8 bytes after trimming. A server can hold 64 timelines including **Default**. Neither Default nor the managed AI timeline can be renamed or removed. Ferry identifies the managed timeline by its bound ID, even if it was named `Agent (2)` or renamed in an older version. A timeline you created yourself called `Agent` is still an ordinary timeline.

The choice belongs to this tab, so another tab can stay in Default. Finish or cancel an active transfer before switching. If you have unsent text, edits or queued files, Ferry asks whether to discard them; cancel the switch to keep working. They won’t be sent to the new timeline. Opening another timeline loads a new page, so a configured local opening lock can ask you to unlock again.

- **What changes:** messages, attachment downloads, Search, Favorites and Export belong to the open timeline. To use the native apps, an older client or `ferry-export`, put the items in **Default**. Those clients do not select named timelines. On an older server, use the single default history.
- **What stays the same:** all timelines share the joined devices and join password. The QR code joins the server, not a private timeline. Another joined device can open or clear the same timeline in the Web app without a separate invitation. Your Web profile, opening lock and display preferences apply to this installation across timelines, not to everyone using the server.
- **Clear or remove:** in the timeline, **Clear history** beside **Select messages** empties it but keeps its name. For an ordinary named timeline, you can also remove the timeline itself: choose **Remove timeline** in the manager. This opens a separate confirmation; it doesn’t delete anything yet. Both actions recall text and files, including older items not yet on screen, and remove their stars. Ferry cannot take back bytes already copied or downloaded, exports or backups. A download already underway may finish or fail; old download links are not a way to recover a cleared file.
- **Confirm the target:** read the name and total message count. Type `Delete timeline` to remove the timeline, or `Delete all` to clear its history and keep it. Use the exact English phrase even if your browser translates the page, then activate the confirmation button. Pressing Enter in the text field does not confirm. Cancel or press Esc to leave the history alone. If the timeline changed, close the dialog and review it again, even if the count looks the same. If another device removed the timeline while you were writing, use the unavailable-timeline screen to copy any unsent text or save queued files before leaving. Choose where to go next; Ferry does not resend your work to Default.
- **If cleanup fails:** an error after confirmation does not mean your history is still there. The server may already have recorded the recalls or removed the timeline entry. If it reports `timeline_cleanup_incomplete`, check the server logs and resolve the storage error before restarting to resume cleanup. Don’t start an older server as a workaround.

## Check free space on your server

Look for the ring around the server icon in the Web sidebar or the native chat header. Hover over it, focus it with the keyboard, or tap it to see how much space is available, the volume’s capacity and the percentage used. The ring fills as the volume fills, including files from outside Ferry on that same volume. It does not measure your phone or computer.

In **Settings → Appearance**, choose a ring, continuous line or segments, or turn the indicator off for just this installation. Turning it back on restores your chosen style. If the server cannot report capacity (including older servers), the indicator has no reading; that does **not** mean the disk is full.

## Chat and export

**Filter the Web timeline:** Use the funnel in the top bar to choose **Media** (photos and videos), **GIFs**, **Links** (messages with an HTTP or HTTPS address), **Voice** (audio with a Ferry recording filename), **Music** (other audio) or **Files** (remaining attachments). Results include older matches from this timeline. Choose **Go to message** to see a result in context, or **All messages** to return to chat. Filtering does not send or clear your draft. An imported or renamed voice clip can appear under Music; Ferry does not listen to audio to classify it.

Your messages appear on the right, other devices’ on the left. Files from one Send can share an expanded bubble (grouping is on by default); each is still its own message. The chat opens at the latest 50 messages. Scroll up to read farther back: Ferry fetches the previous 50 before you reach the top, keeping the message you’re reading in place. You don’t need to load a message into chat to find it: Search looks through the full timeline for text and attachment **names**, not file contents. Search and Favorites show the newest matches first. Scroll down and Ferry fetches the next 50 before you reach the end of the list. Loading older pages does not remove messages from the server. If the native app asks for a server update, upgrade the server first and reconnect; an older server cannot supply the latest-page snapshot.

In the Web app, [Settings → Writing and sending](images/features/paste-options.png) controls two separate choices:

- **Pasted text over 64 KiB:** when the paste exceeds 65,536 UTF-8 bytes, Ferry asks before queuing it as a `.txt` file by default. Choose direct queuing to skip the question, or turn off **Offer .txt for long pasted text** to paste as text. Pasting never sends.
- **Physical keyboard:** by default, Enter sends from the composer and Shift+Enter adds a line. Choose **Ctrl/⌘+Enter sends** to use Enter for a new line and Ctrl+Enter (⌘+Enter on a Mac) to send.

### Act on a file group (Web)

Right-click or long-press the group header or background, or focus the header and press **Shift+F10**. The highlight tells you the target: the whole group, or just one file if you opened its tile’s menu instead. Clicking the header normally expands or collapses it.

- A group action uses the files represented by that group **in the view where you opened the menu**, even when the group is collapsed. If a send had five files and Search shows two, only those two are in scope. Favorites likewise excludes unstarred siblings. Newly arrived members aren’t silently added to an action.
- **Save group** starts one streamed ZIP of those originals (up to 200), without `conversation.txt`, other groups or nonmatching files. It never falls back to **Download all (.zip)**. Use the full export below if you want the entire conversation.
- **Favorite group** adds the missing shared stars; **Unfavorite group** is available when all are starred. Both **Unfavorite group** and **Delete group** ask once and show the affected count. Removing stars keeps the files; deleting recalls the originals across devices, not copies already downloaded. If some deletions fail, check the result before retrying those files.
- To delete a different set, enter **Select messages** in chat. Without moving the bubbles, the group checkbox shows none, some (a dash), or all selected. Toggle the group, adjust individual checkboxes, then confirm the count. Cancel makes no changes.

### Browse images and set your avatar (Web)

Open a message image to browse the eligible attachments already displayed in that chat, Search or Favorites view, in display order. The gallery does not search the archive, expand collapsed groups or add other members of a search result. Use the side arrows or ←/→ keys to go from last to first and first to last. With only one image there is no next or previous. You can also pick a thumbnail in the strip at the bottom. The current item stays centered with up to two neighbors on each side and empty space beyond the ends. The gallery does not load every original at once. In tap-to-preview mode, selecting an image allows that file to load, not its unseen neighbors. Images above **8 MiB** are downloads, not gallery items. **Save** downloads the current original under its filename, not a thumbnail. If the image fails to load, use **Retry**; **Esc** closes the viewer.

To change your Web avatar, open **Settings → Local profile → Choose photo**. Use a PNG or JPEG up to 2 MiB and 4096 pixels on each side. Drag (or use the arrow keys), then adjust **Zoom** and **Angle** until the subject fits the frame. The dimmed surround shows the area beyond the avatar; **Reset** lets you start over. **Save** stores the 128 × 128 pixel crop in this browser for this Ferry origin; **Cancel** or locking Ferry discards the draft. Neither the source nor the result is uploaded. Viewing the saved avatar doesn’t open the attachment gallery.

### Take a photo or record a video (Android and iOS)

Tap the **camera** beside the microphone in chat. Choose a photo or video, then use the system camera to capture and confirm it. Back in Ferry, the file is in your outgoing queue: tap **Send** to share it, or remove it to discard it. Cancelling in the camera leaves your text and other attachments untouched. To send something you already took, use the attachment picker instead. Camera files have the same 512 MiB limit as other attachments. On iOS, each clip is also limited to ten minutes. If a video is too large, record a shorter clip.

### Record a voice message

Tap the microphone beside **Send** and allow microphone access when prompted. **Stop** adds the take to your outgoing attachments; **Discard** throws it away. Review or remove the queued file before pressing **Send**. The server receives an ordinary audio file, not a transcription. Recording stops after ten minutes and never continues in the background.

In a browser, live recording requires HTTPS or localhost. On a plain HTTP LAN address, the microphone button opens the system audio picker instead. Depending on the device, it may offer both recording and existing audio files. The native apps do not have this browser limitation.

The Web recorder adapts [MDN Web Dictaphone](https://github.com/mdn/dom-examples/tree/b0f3c05e173c4a9e3434bc4d2933283fcf8d8d7b/media/web-dictaphone) (CC0). The native clients adapt the [Android](https://github.com/llfbandit/record/tree/0cbcc3bcf9f98bcb48d34c937fccfd0d8e1b6f84/record_android) and [Apple](https://github.com/llfbandit/record/tree/f52d5fce76f700a6c386a2b79c5b8bfe0ebe5509/record_darwin) recorders from llfbandit/record (BSD-3-Clause).

### Play or save an attached recording

Tap **Play** on a supported audio or video attachment to stream it from your Ferry server. Playback and saving are separate: use the file card or its save action to keep the original, even if playback fails. MP4 with H.264 video and AAC audio is a good choice across devices. MKV attachments have no inline player. Download the original to open it in a compatible player. WebM and MOV playback depends on the codecs your browser or phone can decode; Ferry does not convert them. Update the server as well as the client for seekable playback.

### Follow a video link or play it here (Web)

With cards and YouTube previews on, visible supported links can fetch a published title and optional description via Ferry, and a thumbnail directly from YouTube. A title opens the original video; only activating a thumbnail loads the privacy-enhanced player in the card. Scrolling the player out of view, leaving the view, locking Ferry or switching previews off removes it. Returning does not restart playback. When available, the description sits below the media and is limited to two lines. No playable thumbnail? Use the original address. A video can open on YouTube but still refuse to play inside Ferry on your LAN. Publisher rules, origin/referrer checks, browser settings and network access all affect playback. **Address only** suppresses all previews. See [Privacy](../PRIVACY.md) for who sees your IP and when the player can see the Ferry origin.

### Export the full conversation

Web **Export** covers only the timeline you opened, even for **Download all (.zip)**. For a folder export, select a parent folder. Reuse the same exporter, folder and browser profile to update `Ferry-<archive_id>/conversation.txt` and `files/`. The transcript lists senders, timestamps, current messages, relative paths and shared stars (`[★]`). Keep the receipts and files intact. **This is a readable copy, not a backup you can restore.**

Android has a folder picker. On Web, verified folder updates need writable-folder support. Without it, choose **Download all (.zip)** for one browser download, including on plain LAN HTTP. The server streams `conversation.txt` and the matching `files/` entries into a standard ZIP using **Store**: no compression pass, temporary archive or retained ZIP. Only a small in-memory ticket expires: the browser has two minutes to **start**, not finish, the download. If you cancel, Ferry stops writing the response; remove any partial download in the browser. A new full-export ZIP is a complete snapshot, not an incremental update. If the archive changes during an export, request a fresh copy rather than relying on an incomplete download.

For just one file, open the individual download list. Use **Previous** and **Next** to browse 25 attachments per page, on a computer or phone. The transcript is listed separately. Paging doesn’t change what the full ZIP or folder export contains. The list shows each file’s type and size immediately. Hover over a supported image to preview it; keyboard focus alone does not load a thumbnail. Activate the download button to save the original. For everything at once, use the ZIP rather than starting a series of browser downloads. Ferry cannot confirm which browser downloads reached disk. The 32 MiB transcript limit applies to the separately prepared browser transcript, not to the streamed ZIP. For more than 100,000 attachments, or a transfer that needs more than 40 minutes, use incremental folder export (or the CLI for Default). For an incremental export of **Default** on plain LAN HTTP, use the CLI on the destination computer (Go 1.26.3+, filesystem with hard links):

```sh
go build -o ferry-export ./cmd/ferry-export
./ferry-export -server http://192.168.1.20:42817 -dest ./MyExports
```

By default it joins as **Ferry Export** and stores its token in your user config directory. If needed, supply the join password via `FERRY_ACCESS_PASSWORD`, not a command-line argument. To export **Default** without joining as a new device, supply a read-only API token (`read`) through `FERRY_DEVICE_TOKEN` instead.

## Other ways to run

| Platform | From this checkout |
| --- | --- |
| Server without Docker | With Go 1.26.3+, `go run ./cmd/ferry -listen 127.0.0.1:42817`; for LAN, add `-lan` and use your private IP. Data defaults to `./ferry-data`; stop before copying it. The Compose backup script is for Docker volumes only. |
| Android 8+ | JDK 17, SDK 37, Build Tools 37.0.0: `cd android && ./gradlew :app:assembleDebug`. Output: `app/build/outputs/apk/debug/app-debug.apk`. A differently signed APK cannot replace an existing installation in place. |
| iOS 26+ | Open [Ferry.xcodeproj](../ios/Ferry/Ferry.xcodeproj) in Xcode; choose the `Ferry` scheme and your team for a device. These iOS changes have source review only; don’t use App Store or TestFlight builds as evidence for this checkout. |

[Product behavior](product-core.md) · [API](../api/openapi.yaml) · [Tabler Icons](../internal/webui/assets/tabler-icons-LICENSE.txt) · [QR Code generator](../internal/webui/assets/qrcodegen-LICENSE.txt)
