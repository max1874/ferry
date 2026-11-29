const messagesElement = document.querySelector("#messages");
const recallToolbar = document.querySelector("#recall-toolbar");
const typeFilterButton = document.querySelector('#timeline-filter');
const filterResetButton = document.querySelector('#timeline-filter-reset');
const TYPE_FILTERS = Object.freeze({media: 'Media', document: 'Files', link: 'Links', music: 'Music', voice: 'Voice', gif: 'GIFs'});
let restoreChatPosition = null;
const selectMessagesButton = document.querySelector("#select-messages");
const cancelSelectionButton = document.querySelector("#cancel-selection");
const recallSelectedButton = document.querySelector("#recall-selected");
const selectionCount = document.querySelector("#selection-count");
const recallResult = document.querySelector("#recall-result");
const chatMenu = createMenuButton(document.querySelector("#chat-more"), document.querySelector("#chat-more-menu"));
const expiryComposer = createExpiryComposer({canChoose: () => !!currentDevice && timelines.ready && localAI.ordinary && !selectingMessages && !sendProgress && chatVisible()});
const sidebar = document.querySelector("#sidebar");
const welcome = document.querySelector("#welcome");
const conversationElement = document.querySelector("#conversation");
const composerShell = document.querySelector("#composer-shell");
const jumpToBottom = document.querySelector('#jump-to-bottom');
const composer = document.querySelector("#composer");
const textInput = document.querySelector("#text");
const photoInput = document.querySelector("#photo");
const fileInput = document.querySelector("#file");
const attachmentPicker = document.querySelector("#attachment-picker");
const attachButton = document.querySelector("#attach");
const attachmentMenu = document.querySelector("#attachment-menu");
const choosePhotosButton = document.querySelector("#choose-photos");
const chooseFilesButton = document.querySelector("#choose-files");
const sendButton = document.querySelector("#send");
const attachmentQueue = document.querySelector("#attachment-queue");
const attachmentTemplate = document.querySelector("#attachment-template");
const composerControls = document.querySelector("#composer-controls");
const statusElement = document.querySelector("#status");
const connectionElement = document.querySelector("#connection");
const accessElement = document.querySelector("#access");
const accessForm = document.querySelector("#access-form");
const accessError = document.querySelector("#access-error");
const httpNotice = document.querySelector("#http-notice");
const passwordField = document.querySelector("#password-field");
const accessPasswordInput = document.querySelector("#access-password");
const deviceNameInput = document.querySelector("#device-name");
const timelineButton = document.querySelector("#timeline-button");
const deviceButton = document.querySelector("#device-button");
const devicesPage = document.querySelector("#devices-page");
// Favorites and Search open from the chat bar only; the sidebar keeps Timeline as their section.
const favoritesButton = document.querySelector("#chat-favorites");
const favoritesPage = document.querySelector("#favorites-page");
const searchButton = document.querySelector("#chat-search");
const searchPage = document.querySelector("#search-page");
const settingsButton = document.querySelector("#settings-button");
const settingsPage = document.querySelector("#settings-page");
const preferences = browserSettings.values;
const exportButton = document.querySelector("#export-button");
const exportPage = document.querySelector("#export-page");
const tagsButton = document.querySelector("#tags-button");
const tagsPage = document.querySelector("#tags-page");
const exportManager = FerryExport.manager({
  session: () => currentDevice && activeView === "export" && authController.signal,
  request: async (path, signal, method = "GET") => {
    const response = await authenticatedFetch(path, {method, cache: "no-store", signal});
    if (signal.aborted) throw new DOMException("Export cancelled.", "AbortError");
    if (response.status === 401) showAccess("This device is no longer connected.");
    if (response.status !== (method === "POST" ? 201 : 200)) {
      if (response.status === 409) throw new Error("The timeline changed. Retry for a fresh export.");
      throw new Error(`Request failed (${response.status}).`);
    }
    return response;
  },
});
const currentDeviceElement = document.querySelector("#current-device");
const deviceList = document.querySelector("#device-list");
const sharedAccess = createSharedAccessSettings();
const integrations = createIntegrations({
  bridgeBinding: () => localAI.bridgeBinding, bridgeTimeline: () => localAI.bridgeTimeline,
  bridgeRevision: () => localAI.bridgeRevision,
  session: () => localGate.open && currentDevice && activeView === 'settings' && !settingsPage.hidden &&
    deviceToken && deviceToken === readStoredToken() && authController.signal,
  request: authenticatedFetch, lostSession: () => showAccess('This device is no longer connected.'),
});
const welcomeGuide = document.querySelector("#welcome-guide");
const welcomeConnectButton = document.querySelector("#welcome-connect");
const welcomeText = document.querySelector("#welcome-text"), ordinaryWelcome = welcomeText.textContent;
const serverAddressInput = document.querySelector("#server-address");
const copyAddressButton = document.querySelector("#copy-address");
const connectStatus = document.querySelector("#connect-status");
const connectHint = document.querySelector("#connect-hint");
const connectQR = document.querySelector("#connect-qr");

// Each mounted figure owns its URL and request, not the original message ID:
// the timeline and a result may both display that same original.
const messageImages = new WeakMap();
const pendingImages = new WeakMap();
const imageRequests = new Map();
const galleryFiles = new WeakMap(); // Eligible message bodies, including tap-to-preview cards.
let imageGallery = null;
const coveredFigures = new Set();
// Loading every image the moment it renders would fetch a whole backlog at
// once; the margin still starts the fetch before the image is on screen.
const imageObserver = new IntersectionObserver((entries) => {
  for (const entry of entries) {
    if (!entry.isIntersecting || !entry.target.isConnected || entry.target.closest('[hidden], details:not([open])')) continue;
    imageObserver.unobserve(entry.target);
    if (imageGallery || document.hidden) coveredFigures.add(entry.target);
    else loadMessageImage(entry.target);
  }
}, { rootMargin: "400px" });
const IMAGE_LOAD_TIMEOUT_MS = 60000;
const historyPaging = document.querySelector('#history-paging');
const historyMore = document.querySelector('#history-more');
const historyStatus = document.querySelector('#history-status');
// Automatic previews decode in the browser. Larger images use the file card
// and browser-managed download, not an authenticated fetch into a blob.
const MAX_IMAGE_PREVIEW_BYTES = 8 * 1024 * 1024;

let historyError = '', touchY = null;
let initialNeedsBottom = false;
const retracted = new Set();
const timelineEdits = createTimelineEdits(editVersion, id => {
  const original = rendered.get(id)?.message;
  if (original) return original;
  // Search omits reply_markup: never reconcile an Agent original from a projection.
  const hit = messageSearch.row(id)?.message;
  return hit?.agent ? undefined : hit;
}, retracted);
let supportsEdit = false;
let supportsSenderPhotos = false; // X-Ferry-Sender-Photos: this device's photo is shared.
let supportsSenderNames = false; // X-Ferry-Sender-Names: this device's profile name is shared.
let supportsReplies = false; // X-Ferry-Replies from this session; older servers hide Reply.
let editor = null;
let sessionLoading = null;
let currentDevice = null;
let deviceToken = "";
let authGeneration = 0;
let authController = new AbortController();
let activityStatus = "";
let connectionError = "";
let sendError = "";
let storageError = "";
let attachmentError = "";
// The ordered list owns its entries. Equal filenames (even the same File
// picked twice) are independent, and removing a chip releases that entry.
const queuedFiles = new WeakMap();
const queuedBatchIDs = new WeakMap();
const queuedExpiry = new WeakMap(); // Frozen with the batch ID: a retried tail keeps its send's expiry.
const EXPIRY_IGNORED = 'This Ferry server did not apply the expiry, so the last message was sent without one. Update the server to send expiring messages.';
const voiceFiles = new WeakSet();
const voicePreview = document.querySelector('#voice-preview');
let previewChip = null;
let previewURL = "";
let sendProgress = "";
// The file upload of the explicit Send in flight: what the bar shows, and its Cancel.
let uploadState = null, sendCancel = null;
const sendProgressBox = document.querySelector('#send-progress'), sendProgressLabel = document.querySelector('#send-progress-label');
const sendProgressBar = document.querySelector('#send-progress-bar'), sendProgressPercent = document.querySelector('#send-progress-percent');
const sendCancelButton = document.querySelector('#send-cancel');
let sendResult = "";
let activeView = "timeline", confirmationVisit = Symbol();
let selectingMessages = false;
let recallingSelection = false;
const rendered = new Map();
// Live connector work in the managed timeline. Never a message: it only
// mirrors the connector's latest snapshot and decorates the reply it became.
const agentProgress = createAgentProgress({
  context: () => ({room: timelines.id, signal: authController.signal,
    active: !!currentDevice && localGate.open && timelines.ready && activeView === 'timeline' && chatVisible() && !document.hidden &&
      !!deviceToken && (!!storageError || readStoredToken() === deviceToken) && localAI.capability?.can_operate === true}),
  request: authenticatedFetch, lostSession: () => showAccess('This device is no longer connected.'),
  list: document.querySelector('#agent-progress'), row: id => rendered.get(id),
  paintText(host, text) {
    // The same address-only projection as final Agent replies, never HTML.
    renderMessageLinks(host, {text}, {links: 'address'});
    host.querySelector('.message-text').formatAnswer?.(text);
  },
  atBottom: () => nearChatBottom(), changed: () => updateJumpToBottom(),
  toBottom: () => window.scrollTo({top: document.documentElement.scrollHeight, behavior: 'instant'}),
  replyArrived: () => void loadMessages(),
});
const batches = fileBatchLayout(messagesElement, () => preferences['group-files'], {selectable: true,
  articleAction: article => interactions.quoteAction(rendered.get(article.dataset.messageId)),
  // A group's Reply quotes its first file as the whole send.
  groupAction: rows => interactions.quoteAction(rows[0], rows.length),
});
const contextActions = batches.context;
const senderRuns = createSenderRuns(messagesElement, {request: authenticatedFetch, message: id => rendered.get(id)?.message,
  agentIcon: () => createIcon(AGENT_ICON_PATHS, 'device-icon agent-icon'), ownDevice: () => currentDevice, localPhoto: () => preferences['profile-photo'],
  localName: () => preferences['profile-name'], capabilities: () => ({photos: supportsSenderPhotos, names: supportsSenderNames}),
  notice: text => { document.querySelector('#preferences-status').textContent = text; }});
const favorites = createFavorites({rows: rendered, recalled: retracted, messagesElement,
  session: () => currentDevice && authController.signal, actionScope: confirmationScope, put: putFavorite, reveal: openFavoriteMessage,
  latest: id => rendered.get(id)?.message || timelineEdits.pending(id), searchRow: id => messageSearch.row(id),
  checkOriginals: timelineEdits.commit,
  fetchPage: (before, signal) => readCurrentOriginals(`/api/v1/messages?history=favorites&limit=${RESULT_PAGE_SIZE}${before ? `&before=${before}` : ''}`, signal),
});
const messageTags = createTags({session: () => currentDevice && timelines.ready && authController.signal,
  request: authenticatedFetch, lostSession: () => showAccess('This device is no longer connected.'),
  room: () => ({id: timelines.id, name: timelines.name || 'Default', rooms: timelines.rooms.map(room => ({id: room.id, name: room.name}))}),
  refreshRooms: () => void timelines.refresh(true), recalled: retracted, messagesElement, openPage: openTagsPage, changed: tagQueriesChanged, filterChanged: tagFilterChanged,
});
// A tag query's membership belongs to the server. Drop a hit that lost the
// tag; say when another message gained it.
function tagQueriesChanged(id, ids) {
  for (const [tags, view] of [[timelineFilter.tags, timelineFilter], [messageSearch.tag ? [messageSearch.tag] : [], messageSearch]]) {
    if (!tags.length) continue;
    const carries = tags.some(tag => ids.includes(tag));
    if (view.has(id)) { if (!carries) view.invalidate(id); }
    else if (carries) view.markChanged();
  }
}
// A stale hit no longer proves a match. Do not import its obsolete body into Favorites.
function hydrateSearchPage(page) {
  const stale = new Set(page.messages.filter(staleSearchHit).map(m => m.id));
  favorites.seedSearch(stale.size ? {...page, messages: page.messages.filter(m => !stale.has(m.id)),
    favorite_changes: page.favorite_changes?.filter(c => !stale.has(c.id))} : page);
}
function fetchSearchPage(params, signal) {
  if (pager.opening) throw new Error('The timeline is still opening. Try again.');
  return readSearchJSON(`/api/v1/search?${new URLSearchParams(params)}`, signal);
}
const timelineFilter = createTimelineFilter({
  isActive: () => currentDevice && localGate.open && timelines.ready && activeView === 'timeline' && !conversationElement.hidden,
  // Repeated kind and tag: any listed type AND any listed tag. One value reads as before.
  fetchPage: ({kinds, tags, ...params}, signal) => fetchSearchPage([...(kinds.length ? kinds : ['all']).map(kind => ['kind', kind]),
    ...tags.map(tag => ['tag', tag]), ...Object.entries(params)], signal),
  hydrate: hydrateSearchPage, isStale: staleSearchHit, reveal: openTimelineOriginal,
  describe: ({kinds, tags}) => [kinds.length ? kinds.map(kind => TYPE_FILTERS[kind]).join(' or ') : 'All',
    ...(tags.length ? [`${tags.length > 1 ? 'Tags' : 'Tag'}: ${tags.map(id => messageTags.tagName(id)).join(' or ')}`] : [])].join(' · '),
  focusTarget: () => typeFilterButton,
});
// Checking an entry adds it to that filter's alternatives; the list keeps the menu's order.
function toggled(chosen, value, order) {
  const next = chosen.includes(value) ? chosen.filter(v => v !== value) : [...chosen, value];
  return order.filter(v => next.includes(v));
}
const typeFilter = createFilterMenu({
  root: document.querySelector('#timeline-filter-control'), button: typeFilterButton,
  menu: document.querySelector('#timeline-filter-menu'), multiple: true, allLabel: 'All',
  onToggle: kind => changeFilter({kinds: toggled(timelineFilter.kinds, kind, Object.keys(TYPE_FILTERS)), tags: timelineFilter.tags}),
  onClear: () => changeFilter({kinds: [], tags: timelineFilter.tags}),
});
const tagFilter = createFilterMenu({
  root: document.querySelector('#timeline-tag-filter-control'), button: document.querySelector('#timeline-tag-filter'),
  menu: document.querySelector('#timeline-tag-filter-menu'), multiple: true, allLabel: 'All tags',
  onToggle: id => changeFilter({kinds: timelineFilter.kinds, tags: toggled(timelineFilter.tags, id, messageTags.filterTags().map(entry => entry.value))}),
  onClear: () => changeFilter({kinds: timelineFilter.kinds, tags: []}),
});
// Reset filters clears both menus at once; it exists only while a filter is applied.
filterResetButton.addEventListener('click', () => {
  changeFilter({kinds: [], tags: []});
  if (filterResetButton.hidden) typeFilterButton.focus({preventScroll: true});
});
const messageSearch = createMessageSearch({
  isActive: () => currentDevice && activeView === 'search' && !searchPage.hidden,
  fetchPage: fetchSearchPage, hydrate: hydrateSearchPage,
  addStar: favorites.addStar, isStale: staleSearchHit,
  goToMessage: openSearchMessage, tagName: id => messageTags.tagName(id),
});

const activeWrites = new Set(), recoveryURLs = [];
const timelineProblem = document.querySelector('#timeline-problem');
const recovery = document.querySelector('#timeline-recovery'), drafts = document.querySelector('#timeline-drafts');
const timelines = createTimelines({
  session: () => currentDevice && localGate.open && authController.signal,
  request: authenticatedFetch, lostSession: () => showAccess('This device is no longer connected.'),
  dirty: () => !!(textInput.value || attachmentQueue.childElementCount || editor || !recovery.hidden || interactions.unresolved || interactions.quoteDraft),
  draftState: () => [confirmationVisit, textInput.value, editor, editor?.input.value, interactions.unresolved, interactions.quoteDraft, !recovery.hidden,
    ...attachmentQueue.children, ...drafts.children, ...Array.from(drafts.querySelectorAll('textarea'), area => area.value)],
  busy: () => !!(voice.busy || interactions.busy || sendProgress || editor?.request || recallingSelection || activeWrites.size || exportManager.busy),
  ordinary: () => localAI.managed ? false : localAI.ordinary || null, disabledRoom: () => localAI.disabledRoom,
  onListChange: () => { localAI.syncOpen(); notifications.catalogChanged(); syncAutoCleanup(); messageTags.timelinesChanged(); },
  onReadyChange() { selectView(activeView); },
  onLost() { preserveUnsent(); selectView('timeline'); resetRoomContent(); },
  onClear(count) {
    invalidateConfirmation();
    // The ACK is a count, not a set of IDs. A post-clear send can already be
    // on screen. Invalidate snapshots, then consume recalls from all four
    // existing cursors; don't let a read started before the ACK race this one.
    if (!localAI.ordinary) { localAI.invalidate(); void localAI.refresh(); }
    resetTimelineFilter(); restoreChatPosition = null;
    historyError = ''; pager.cleared();
    batches.clearActions(); messageSearch.reset(); exportManager.reset();
    setRecallResult(`Cleared ${count} ${count === 1 ? 'message' : 'messages'}.`);
    selectView('timeline'); void loadMessages();
    textInput.focus({preventScroll: true});
  },
});
const autoCleanup = createAutoCleanup({
  session: () => currentDevice && localGate.open && timelines.ready && authController.signal,
  request: authenticatedFetch, lostSession: () => showAccess('This device is no longer connected.'),
  timeline: () => timelines.managed ? {id: timelines.id, name: timelines.name, retention: timelines.retention} : null,
  noted: (id, seconds) => timelines.noteRetention(id, seconds),
  fallbackFocus: () => chatMenu.button.closest('[hidden]') ? textInput : chatMenu.button,
});
function syncAutoCleanup() {
  autoCleanup.sync(!messagesElement.hidden && timelines.managed && !selectingMessages, selectingMessages);
  chatMenu.sync();
}

const pager = createTimelinePager({
  session: () => currentDevice && timelines.ready && authController.signal,
  read: (path, signal) => FerryExport.bounded(signal, s => readCurrentOriginals(path, s)), favoriteQuery: () => favorites.query() + messageTags.query(),
  applyHistory, applyFeed, captureAnchor: captureTimelineAnchor, changed: updateHistoryControls,
  failed(reason, older) {
    if (older) { historyError = `Could not load older messages: ${reason}`; return; }
    connectionElement.textContent = 'Offline';
    connectionError = reason; void sidebarUI.sync(); favorites.failed(reason); renderStatus();
  },
});

const historyMotion = createHistoryPrefetch({
  measure: () => !pager.before || !chatVisible() ? null : {y: Math.max(0, -messagesElement.getBoundingClientRect().top),
    viewport: window.visualViewport?.height || window.innerHeight, extent: document.documentElement.scrollHeight},
  canLoad: () => pager.before && !pager.busy && !historyError && !document.hidden && !imageGallery && !document.querySelector('dialog[open]'),
  load: loadHistoryPage,
});

const serverNotice = document.getElementById('server-notice'), ordinaryNotice = serverNotice.textContent;
let allowPreviews = true;
const localAI = createLocalAI({
  session: () => currentDevice && localGate.open && authController.signal,
  room: () => timelines.id, refreshTokens: () => integrations.refreshSummary(true),
  settingsOpen: () => currentDevice && activeView === 'settings' && !settingsPage.hidden && localGate.open,
  request: authenticatedFetch, lostSession: () => showAccess('This device is no longer connected.'),
  listed: timelines.listed, bindingChanged: timelines.bindingChanged,
  openRoom(id, status) {
    const visit = confirmationVisit, revision = localAI.bridgeRevision;
    const current = () => visit === confirmationVisit && activeView === 'settings' && !settingsPage.hidden &&
      localAI.bridgeTimeline === id && localAI.bridgeRevision === revision && localAI.disabledRoom !== id;
    if (timelines.openManaged(id, status, current)) selectView('timeline');
  },
  changed() {
    // The Agent timeline is a conversation with the connector, not a place to pass things between devices.
    welcomeText.textContent = localAI.managed ? 'Write to your AI connector, or type / for its commands. Then press Send.' : ordinaryWelcome;
    welcomeConnectButton.hidden = !!localAI.managed;
    serverNotice.textContent = localAI.managed ? 'Shared on Ferry. The AI connector receives submitted turns and may forward them to a connected service.' :
      localAI.ordinary ? ordinaryNotice : 'Shared on this Ferry server.';
    if (allowPreviews !== localAI.ordinary) {
      allowPreviews = localAI.ordinary;
      syncLinkPreviews();
      if (currentDevice) {
        favorites.preferenceChanged('links'); messageSearch.preferenceChanged('links'); timelineFilter.preferenceChanged('links');
        for (const {body, message} of rendered.values()) if (message.kind === 'text') renderPreviewText(body, message);
      }
    }
    integrations.bindingChanged(); updateComposer();
  },
});
const interactions = createTimelineInteractions({
  context: () => ({room:timelines.id, ordinary:localAI.ordinary, cap:localAI.capability,
    hint:'Message the AI connector', status:localAI.chatStatus(attachmentQueue.childElementCount),
    active:!!currentDevice && localGate.open && timelines.ready && activeView === 'timeline' && chatVisible() &&
      !!deviceToken && (!!storageError || readStoredToken() === deviceToken), visit:confirmationVisit,
    blocked:!!(sendProgress || editor || selectingMessages || voice.busy), files:attachmentQueue.childElementCount, signal:authController.signal,
    replies:supportsReplies}),
  input:textInput, send:sendButton, changed:updateComposer, currentRow:id => rendered.get(id),
  recheck() { localAI.invalidate(); void localAI.refresh(); },
  request:authenticatedFetch, lostSession:() => showAccess('This device is no longer connected.'),
  upload:uploadMediaFile, recalled:id => retracted.has(id),
  captureFiles() {
    const chips = Array.from(attachmentQueue.children);
    return {files:chips.map(chip => queuedFiles.get(chip)), clear:() => chips.forEach(chip => chip.remove()),
      current:() => attachmentQueue.childElementCount === chips.length && chips.every((chip,i) => attachmentQueue.children[i] === chip)};
  },
  prefill(text) { textInput.value = text; resizeComposer(); updateComposer(); },
  accepted(draft) {
    if (draft !== undefined && textInput.value === draft) { textInput.value = ''; resizeComposer(); }
    // Use the existing live poll/follow policy; a click in older history must not jump to the bottom.
    void loadMessages();
  },
});

const notifications = createNotifications({
  session: () => currentDevice && localGate.open && timelines.ready && authController.signal,
  room: () => timelines.id, rooms: () => timelines.rooms, managed: () => localAI.bridgeTimeline,
  request: authenticatedFetch, lostSession: () => showAccess('This device is no longer connected.'),
  open(target) {
    if (document.querySelector('dialog[open]')) return; // Never act under a modal.
    // Like the sidebar's Timeline item, except that a running export keeps its page.
    if (target === timelines.id) { if (activeView !== 'timeline' && !exportManager.busy) selectView('timeline'); return; }
    // The same native control and review (unsent work, busy transfers) as choosing the name.
    const select = document.querySelector('#timeline-select');
    select.value = target; select.dispatchEvent(new Event('change'));
  },
});
// A reply choice is an Agent turn too; ask inside the click, before it submits.
messagesElement.addEventListener('click', event => {
  if (event.target.closest?.('.reply-keyboard button')) notifications.agentTurn(localAI.capability);
}, true);

function voiceSession() {
  return currentDevice && localGate.open && timelines.ready && activeView === 'timeline' && !document.hidden &&
    chatVisible() && !selectingMessages && !editor && !sendProgress && !interactions.attachmentsLocked &&
    !document.querySelector('dialog[open]') && authController.signal;
}
const voice = createVoiceRecorder({session:voiceSession, report:setAttachmentError, changed:updateComposer,
  beforeStart() {
    setAttachmentMenuOpen(false);
    FerryMedia.stop(); voicePreview.pause();
  },
  stage(file) { voiceFiles.add(file); stageAttachments([file]); sendButton.focus({preventScroll:true}); },
});

// Include the local-only preview in the same one-player handoff as sent attachments.
voicePreview.addEventListener('play', () => FerryMedia.stop());
document.addEventListener('play', event => { if (event.target.closest?.('ferry-media')) voicePreview.pause(); }, true);

function discardRecovery() {
  for (const url of recoveryURLs.splice(0)) URL.revokeObjectURL(url);
  drafts.replaceChildren(); recovery.hidden = true;
}

function recoverText(name, value) {
  if (!value) return;
  const label = document.createElement('label'), area = document.createElement('textarea');
  area.readOnly = true; area.value = value; label.append(name, area); drafts.append(label);
  recovery.hidden = false;
  return area;
}

function recoverRecalledEdit(e) {
  // Textareas normalize newlines. Don't retain recalled, unmodified text just
  // because the posted version used CRLF or changed while the editor was open.
  const value = e.input.value, matches = posted => value === posted.replace(/\r\n?/g, '\n');
  if (!value || matches(e.baseText) || matches(e.row.message.text)) return;
  recallToolbar.after(recovery);
  const area = recoverText('Unsent edit of a recalled message', value);
  const discard = document.createElement('button');
  discard.type = 'button'; discard.className = 'secondary'; discard.textContent = 'Discard unsent edit';
  discard.onclick = () => {
    area.parentElement.remove(); discard.remove(); recovery.hidden = !drafts.childElementCount;
  };
  drafts.append(discard);
  return area;
}

// A peer can remove the room during a send. Keep every unacknowledged file and
// the user's draft/edit available locally; never move them to the next composer.
function preserveUnsent() {
  // Take any previously recovered edit along to the unavailable-room view.
  timelineProblem.querySelector('.timeline-buttons').before(recovery);
  recoverText('Unsent message', textInput.value);
  recoverText('Unsent edit', editor?.input.value);
  for (const chip of attachmentQueue.children) {
    const file = queuedFiles.get(chip), link = document.createElement('a');
    link.href = URL.createObjectURL(file); recoveryURLs.push(link.href);
    link.download = file.name; link.textContent = `Save queued file: ${file.name}`; drafts.append(link);
  }
  recovery.hidden = !drafts.childElementCount;
}

function resetRoomContent() {
  invalidateConfirmation();
  authGeneration++; authController.abort(); authController = new AbortController();
  activeWrites.clear(); interactions.reset(); localAI.invalidate();
  imageGallery?.close(); FerryLinkPreview.reset(); favorites.reset(); messageTags.reset(); messageSearch.reset(); exportManager.reset();
  resetTimeline(); setAttachmentMenuOpen(false); expiryComposer.reset(); autoCleanup.close(false);
  sendProgress = sendResult = activityStatus = connectionError = sendError = attachmentError = '';
  updateComposer(); renderStatus();
}

const DEVICE_ICON_PATHS = Object.freeze({
  iphone: ["M6 5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V5", "M11 4h2", "M12 17v.01"],
  ipad: ["M5 4a1 1 0 0 1 1-1h12a1 1 0 0 1 1 1v16a1 1 0 0 1-1 1H6a1 1 0 0 1-1-1V4", "M11 17a1 1 0 1 0 2 0 1 1 0 0 0-2 0"],
  mac: ["M3 5a1 1 0 0 1 1-1h16a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V5", "M7 20h10", "M9 16v4", "M15 16v4"],
  android: ["M4 10v6", "M20 10v6", "M7 9h10v8a1 1 0 0 1-1 1H8a1 1 0 0 1-1-1V9a5 5 0 0 1 10 0", "M8 3l1 2", "M16 3l-1 2", "M9 18v3", "M15 18v3"],
  windows: ["M17.8 20l-12-1.5A2 2 0 0 1 4 16.6V7.4a2 2 0 0 1 1.8-1.9l12-1.5A2 2 0 0 1 20 5.9V18a2 2 0 0 1-2.2 1.9V20", "M12 5v14", "M4 12h16"],
  browser: ["M4 8h16", "M4 6a2 2 0 0 1 2-2h12a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6", "M8 4v4"],
});
// The AI connector's default photo: Tabler's robot, drawn like the device icons.
const AGENT_ICON_PATHS = Object.freeze(["M6 6a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V6", "M12 2v2", "M9 12v9", "M15 12v9",
  "M5 16l4-2", "M15 14l4 2", "M9 18h6", "M10 8v.01", "M14 8v.01"]);

// Tabler icons, like the device icons above.
const ACTION_ICON_PATHS = Object.freeze({
  copy: ["M7 9.667A2.667 2.667 0 0 1 9.667 7h8.666A2.667 2.667 0 0 1 21 9.667v8.666A2.667 2.667 0 0 1 18.333 21H9.667A2.667 2.667 0 0 1 7 18.333z", "M4.012 16.737A2.005 2.005 0 0 1 3 15V5c0-1.1.9-2 2-2h10c.75 0 1.158.385 1.5 1"],
  copied: ["M5 12l5 5L20 7"],
  save: ["M12 3v12m-5-5 5 5 5-5", "M4 16v4h16v-4"],
  edit: ["M4 20l4-1 12-12-3-3L5 16z", "M14 7l3 3"],
  favorite: ["m12 3 2.8 5.7 6.2.9-4.5 4.4 1.1 6.2-5.6-3-5.6 3 1.1-6.2L3 9.6l6.2-.9z"],
  recall: ["M4 7h16", "M10 11v6", "M14 11v6", "M5 7l1 12a2 2 0 0 0 2 2h8a2 2 0 0 0 2-2l1-12", "M9 7V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v3"],
});

const localDeviceKind = defaultDeviceKind();
deviceNameInput.value = defaultDeviceName(localDeviceKind);

function defaultDeviceKind() {
  const platform = navigator.userAgentData?.platform || navigator.platform || "";
  const userAgent = navigator.userAgent || "";
  if (/ipad/i.test(platform) || /ipad/i.test(userAgent) || /mac/i.test(platform) && navigator.maxTouchPoints > 1) return "ipad";
  if (/iphone|ipod/i.test(platform) || /iphone|ipod/i.test(userAgent)) return "iphone";
  if (/android/i.test(platform) || /android/i.test(userAgent)) return "android";
  if (/mac/i.test(platform)) return "mac";
  if (/win/i.test(platform)) return "windows";
  return "browser";
}

function defaultDeviceName(kind) {
  return { iphone: "iPhone Web", ipad: "iPad Web", mac: "Mac Web", android: "Android Web", windows: "Windows Web", browser: "Web Browser" }[kind];
}

function createDeviceIcon(kind) {
  return createIcon(DEVICE_ICON_PATHS[kind] || DEVICE_ICON_PATHS.browser, "device-icon");
}

function createIcon(paths, className) {
  const namespace = "http://www.w3.org/2000/svg";
  const icon = document.createElementNS(namespace, "svg");
  icon.setAttribute("class", className);
  icon.setAttribute("viewBox", "0 0 24 24");
  icon.setAttribute("aria-hidden", "true");
  icon.setAttribute("focusable", "false");
  for (const pathData of paths) {
    const path = document.createElementNS(namespace, "path");
    path.setAttribute("d", pathData);
    icon.append(path);
  }
  return icon;
}

function readStoredToken() {
  try {
    return localStorage.getItem("ferry_device_token") || "";
  } catch {
    return "";
  }
}

function storageWritable() {
  try {
    localStorage.setItem("ferry_storage_probe", "1");
    localStorage.removeItem("ferry_storage_probe");
    return true;
  } catch {
    return false;
  }
}

function storeToken(token) {
  try {
    localStorage.setItem("ferry_device_token", token);
    return true;
  } catch {
    return false;
  }
}

function resetTimeline(supportsHistory = true) {
  agentProgress.reset();
  resetTimelineFilter(); restoreChatPosition = null;
  historyError = ''; initialNeedsBottom = false; touchY = null;
  pager.reset(supportsHistory);
  supportsEdit = false;
  messagesElement.classList.remove("supports-edit");
  closeEditor();
  timelineEdits.clear();
  retracted.clear();
  rendered.clear();
  batches.reset();
  for (const figure of messagesElement.querySelectorAll('.message-image')) disposeFigure(figure);
  senderRuns.reset();
  messagesElement.replaceChildren();
  resetMessageSelection();
  welcome.hidden = false;
  // The guide belongs to a timeline known to be empty, not one still loading.
  welcomeGuide.hidden = true;
}

function fileSizeError(file) {
  return file.size > FerryFileLimit.maxBytes ? `“${file.name}” is too large. The limit is ${FerryFileLimit.maxMiB} MiB per file.` : "";
}

function setAttachmentError(message) {
  sendResult = "";
  attachmentError = message;
  renderStatus();
}

function stageAttachments(files, { fromDrop = false } = {}) {
  if (!currentDevice || !timelines.ready || !chatVisible() || sendProgress || interactions.attachmentsLocked || voice.busy || !files.length) return;
  if (fromDrop && localAI.ordinary && !attachmentQueue.childElementCount && textInput.value.length) {
    return setAttachmentError("Send or clear your text draft before dropping files.");
  }
  let firstError = "";
  let rejected = 0;
  for (const file of files) {
    // Managed turns validate the whole selection before any upload; never
    // silently make a smaller turn by filtering a file at picker/drop time.
    const error = localAI.ordinary && fileSizeError(file);
    if (error) {
      if (!rejected) firstError = error;
      rejected++;
      continue;
    }
    const chip = attachmentTemplate.content.firstElementChild.cloneNode(true);
    const name = chip.querySelector(".file-name");
    if (voiceFiles.has(file)) chip.querySelector('.file-kind-icon').replaceChildren(document.querySelector('#voice-record svg').cloneNode(true));
    name.textContent = name.title = file.name;
    chip.querySelector(".remove-file").setAttribute("aria-label", `Remove ${file.name}`);
    queuedFiles.set(chip, file);
    attachmentQueue.append(chip);
  }
  setAttachmentError(firstError + (rejected > 1 ? ` ${rejected} files were not added.` : ""));
  setAttachmentMenuOpen(false);
  updateComposer();
}

function pastedImage(event) {
  const files = Array.from(event.clipboardData?.files || []);
  const directImage = files.find((file) => file.type.startsWith("image/"));
  if (directImage) return directImage;
  for (const item of Array.from(event.clipboardData?.items || [])) {
    if (item.kind === "file" && item.type.startsWith("image/")) return item.getAsFile();
  }
  return null;
}

function setAttachmentMenuOpen(open) {
  attachmentMenu.hidden = !open;
  attachButton.setAttribute("aria-expanded", String(open));
  if (open) choosePhotosButton.focus();
}

function syncLinkPreviews() {
  let root = null;
  if (currentDevice && localGate.open && !document.hidden && !document.querySelector('.viewer')) {
    if (!conversationElement.hidden) root = messagesElement.hidden ? document.getElementById('timeline-filter-results') : messagesElement;
    else if (!searchPage.hidden) root = document.querySelector('#search-results');
    else if (!favoritesPage.hidden) root = document.querySelector('#favorites-results');
  }
  FerryMedia.check();
  FerryLinkPreview.setActiveView(localAI.ordinary && preferences.links === 'card' ? root : null);
}
document.addEventListener('visibilitychange', () => {
  if (document.hidden) { invalidateConfirmation(); localAI.invalidate(); interactions.closeMenu(); imageGallery?.close(); }
  else { resumeUncoveredFigures(); if (currentDevice && (!localAI.ordinary || activeView === 'settings')) void localAI.refresh(); }
  updateComposer(); syncLinkPreviews();
});

// A background row may remain mounted after navigation. Consent belongs to a
// visit to its actual surface, not just an ID that still exists in the feed.
function invalidateConfirmation() {
  confirmationVisit = Symbol();
  cancelConfirmation();
}
// Room switches and retries replace this document rather than calling selectView.
window.addEventListener('beforeunload', invalidateConfirmation);
function confirmationScope(origin) {
  const page = {timeline: conversationElement, favorites: favoritesPage, search: searchPage, settings: settingsPage, tags: tagsPage}[activeView];
  return localGate.open && currentDevice && !authController.signal.aborted && deviceToken &&
    (storageError || deviceToken === readStoredToken()) && !document.hidden && (activeView === 'settings' || timelines.ready) &&
    page?.contains(origin) && origin.isConnected && !origin.closest('[hidden], [inert], fieldset:disabled, details:not([open])') &&
    !document.querySelector('dialog[open]') && confirmationVisit;
}

function showAccess(message = "", clearCredential = true, passwordRequired = false) {
  invalidateConfirmation();
  resetTimelineFilter(); restoreChatPosition = null;
  timelines.disconnect(); discardRecovery(); activeWrites.clear();
  batches.clearActions();
  settingsPage.hidden = true;
  browserSettings.suspend();
  senderRuns.reset();
  localGate.clearPasswords();
  sharedAccess.disconnect();
  accessPasswordInput.value = "";
  document.querySelectorAll('.viewer').forEach(viewer => viewer.click());
  favoritesPage.hidden = true;
  favorites.reset();
  tagsPage.hidden = true;
  messageTags.reset();
  messageSearch.reset();
  searchPage.hidden = true;
  exportManager.reset();
  exportPage.hidden = true;
  closeEditor();
  FerryLinkPreview.reset();
  authController.abort();
  authController = new AbortController();
  authGeneration += 1;
  currentDevice = null; supportsReplies = supportsSenderPhotos = supportsSenderNames = false; interactions.reset(); localAI.reset(false); notifications.reset();
  sendProgress = sendResult = "";
  resetMessageSelection();
  setAttachmentMenuOpen(false); expiryComposer.reset(); autoCleanup.close(false);
  if (clearCredential) {
    resetTimeline();
    activeView = "timeline";
    deviceToken = "";
    // localStorage is shared by every same-origin tab. A stale tab must not
    // delete a newer token written by another tab; a successful join replaces it.
    textInput.value = "";
    attachmentQueue.replaceChildren();
    attachmentError = "";
    activityStatus = "";
    sendError = "";
    storageError = "";
    resizeComposer();
    updateComposer();
  }
  accessElement.hidden = !localGate.open;
  sidebar.hidden = true; sidebarUI.reset(); void sidebarUI.sync();
  passwordField.hidden = !passwordRequired;
  // Behind a deployer's TLS proxy the page itself is HTTPS, and the warning
  // would be false.
  httpNotice.hidden = location.protocol === "https:";
  conversationElement.hidden = true;
  devicesPage.hidden = true;
  composerShell.hidden = true;
  deviceButton.hidden = true;
  connectionElement.textContent = passwordRequired ? "Password required" : "Connect";
  accessError.textContent = message;
  connectionError = "";
  agentProgress.sync(); // No session: stop watching, keep any reply decorations.
}

function chatVisible() { return !conversationElement.hidden && !messagesElement.hidden; }

function canChangeFilter() {
  return currentDevice && timelines.ready && !pager.opening && activeView === 'timeline' && !conversationElement.hidden &&
    !editor && !selectingMessages && !recallingSelection && !sendProgress && !voice.busy && !interactions.busy;
}

function resetTimelineFilter() {
  if (timelineFilter.active) timelineFilter.reset();
  messagesElement.hidden = false; syncFilterControls();
}

// The controls only paint the filter's applied query; the visit owns it.
function syncFilterControls() {
  const {kinds, tags} = timelineFilter, entries = messageTags.filterTags();
  const types = kinds.map(kind => TYPE_FILTERS[kind]), disabled = !canChangeFilter();
  typeFilter.render({entries: Object.entries(TYPE_FILTERS).map(([value, label]) => ({value, label})), chosen: kinds, disabled,
    text: !types.length ? 'All' : types.length === 1 ? types[0] : `${types[0]} +${types.length - 1}`,
    name: `Filter by type: ${types.length ? types.join(', ') : 'all'}`});
  const names = tags.map(id => entries.find(entry => entry.value === id)?.label || 'Tag');
  tagFilter.render({entries, chosen: tags, hidden: !entries.length, disabled,
    text: !names.length ? 'Tags' : names.length === 1 ? names[0] : `${names.length} tags`, name: `Filter by tag: ${names.length ? names.join(', ') : 'all tags'}`});
  filterResetButton.hidden = !kinds.length && !tags.length; filterResetButton.disabled = disabled;
}
function syncFilterDisabled() {
  if (typeFilterButton.disabled === canChangeFilter() || !document.querySelector('#timeline-filter-menu').children.length) syncFilterControls();
}

// The tag catalog changed. A chosen tag that was deleted or left this timeline
// cannot be read again: it drops out of the filter, and the rest stays applied.
function tagFilterChanged(known) {
  const kept = known ? timelineFilter.tags.filter(messageTags.filterTag) : timelineFilter.tags;
  if (kept.length === timelineFilter.tags.length) { syncFilterControls(); return; }
  invalidateConfirmation();
  if (timelineFilter.kinds.length || kept.length) {
    timelineFilter.show({kinds: timelineFilter.kinds, tags: kept}); syncFilterControls(); return;
  }
  resetTimelineFilter(); syncTimelineSurface();
  restoreChatPosition?.(); restoreChatPosition = null; historyMotion.sync();
}

function syncTimelineSurface() {
  messagesElement.hidden = timelineFilter.active;
  const wasHidden = composerShell.hidden;
  composerShell.hidden = !chatVisible();
  if (wasHidden && !composerShell.hidden) resizeComposer();
  updateHistoryControls(); updateJumpToBottom(); renderRecallToolbar();
  for (const [figure, request] of imageRequests) if (figure.closest('[hidden]')) request.abort();
  syncLinkPreviews(); agentProgress.sync();
}

// Both filters propose a query; types and tags narrow the same results.
function changeFilter({kinds, tags}) {
  if (!canChangeFilter() || document.hidden || document.querySelector('dialog[open]') ||
      !kinds.every(kind => Object.hasOwn(TYPE_FILTERS, kind)) || !tags.every(messageTags.filterTag)) {
    syncFilterControls(); return;
  }
  const same = (a, b) => a.length === b.length && a.every(value => b.includes(value));
  if (same(kinds, timelineFilter.kinds) && same(tags, timelineFilter.tags)) { syncFilterControls(); return; }
  const empty = !kinds.length && !tags.length;
  invalidateConfirmation(); touchY = null;
  if (!timelineFilter.active) {
    const y = window.scrollY, anchor = captureTimelineAnchor();
    restoreChatPosition = () => { window.scrollTo({top: y, behavior: 'instant'}); anchor(); };
    batches.clearActions(); setAttachmentMenuOpen(false); pager.leave();
  }
  if (empty) resetTimelineFilter();
  else { timelineFilter.show({kinds, tags}); syncFilterControls(); }
  syncTimelineSurface();
  if (empty) { restoreChatPosition?.(); restoreChatPosition = null; }
  historyMotion.sync();
}

function selectView(view) {
  if (!localGate.open) return;
  if (view !== activeView) { invalidateConfirmation(); imageGallery?.close(); }
  if (activeView === 'settings') integrations.close();
  if (activeView === 'settings' && view !== 'settings') {
    browserSettings.suspend();
    localGate.clearPasswords();
    sharedAccess.clear();
  }
  if (activeView === 'timeline' && view !== 'timeline') {
    touchY = null; pager.leave(); batches.clearActions();
  }
  if (activeView === "search" && view !== "search") messageSearch.leave();
  activeView = view;
  if (view !== "timeline") {
    contextActions.close();
    if (view !== 'favorites' && view !== 'settings' && !recallingSelection) resetMessageSelection();
  }
  const connected = Boolean(currentDevice);
  const roomActive = connected && timelines.ready;
  timelineProblem.hidden = !connected || roomActive || view === 'devices' || view === 'settings';
  const timelineActive = roomActive && view === "timeline";
  const devicesActive = connected && view === "devices";
  const settingsActive = connected && view === 'settings';
  settingsPage.hidden = !settingsActive;
  integrations.refreshSummary();
  settingsButton.classList.toggle('is-active', settingsActive);
  if (settingsActive) settingsButton.setAttribute('aria-current', 'page');
  else settingsButton.removeAttribute('aria-current');
  const favoritesActive = roomActive && view === "favorites";
  if (favoritesPage.hidden === favoritesActive) {
    favoritesPage.hidden = !favoritesActive;
    favorites.viewChanged();
  }
  const searchActive = roomActive && view === "search";
  searchPage.hidden = !searchActive;
  const exportActive = roomActive && view === "export";
  if (!exportActive) exportManager.stop();
  exportPage.hidden = !exportActive;
  exportButton.classList.toggle("is-active", exportActive);
  if (exportActive) exportButton.setAttribute("aria-current", "page");
  else exportButton.removeAttribute("aria-current");
  const tagsActive = roomActive && view === "tags";
  if (tagsPage.hidden === tagsActive) { tagsPage.hidden = !tagsActive; messageTags.pageChanged(); }
  tagsButton.classList.toggle("is-active", tagsActive);
  if (tagsActive) tagsButton.setAttribute("aria-current", "page");
  else tagsButton.removeAttribute("aria-current");
  conversationElement.hidden = !timelineActive;
  if (!timelineActive) resetTimelineFilter();
  devicesPage.hidden = !devicesActive;
  // Search and Favorites belong to the timeline section: Timeline stays marked and returns to the chat.
  const timelineSection = timelineActive || favoritesActive || searchActive;
  timelineButton.classList.toggle("is-active", timelineSection);
  deviceButton.classList.toggle("is-active", devicesActive);
  if (timelineSection) timelineButton.setAttribute("aria-current", timelineActive ? "page" : "true");
  else timelineButton.removeAttribute("aria-current");
  if (devicesActive) deviceButton.setAttribute("aria-current", "page");
  else deviceButton.removeAttribute("aria-current");
  if (settingsActive) {
    localGate.settings();
    void sharedAccess.load(); void localAI.refresh();
  }
  syncTimelineSurface();
  if (chatVisible() && restoreChatPosition) { restoreChatPosition(); restoreChatPosition = null; }
  historyMotion.sync(); // A view switch can change the document's offset without a scroll gesture.
}

async function showApp(device, headers) {
  if (!localGate.open) return;
  invalidateConfirmation();
  imageGallery?.close();
  FerryLinkPreview.reset();
  batches.clearActions();
  favorites.reset();
  messageTags.reset();
  messageSearch.reset();
  exportManager.reset();
  closeEditor();
  authController.abort();
  authController = new AbortController();
  authGeneration += 1;
  currentDevice = device;
  resetTimeline(headers.get('X-Ferry-History') === '1'); // Reset the rows and all four cursors together.
  supportsSenderPhotos = headers.get('X-Ferry-Sender-Photos') === '1';
  supportsSenderNames = headers.get('X-Ferry-Sender-Names') === '1';
  // This browser's local photo and name are the device's shared photo and name.
  if (supportsSenderPhotos || supportsSenderNames) void senderRuns.share();
  sendProgress = sendResult = "";
  activityStatus = "";
  connectionError = "";
  accessElement.hidden = true;
  sidebar.hidden = false;
  deviceButton.hidden = false;
  currentDeviceElement.textContent = `Current device: ${device.name}`;
  connectionElement.textContent = "Local";
  void sidebarUI.sync();
  accessError.textContent = "";
  supportsReplies = headers.get('X-Ferry-Replies') === '1';
  interactions.reset(); localAI.reset(headers.get('X-Ferry-Local-AI') === '1');
  if (!localAI.ordinary) await localAI.refresh(); // Classify named drafts and links before opening history.
  if (currentDevice !== device || !localGate.open) return;
  await timelines.connect(headers.get('X-Ferry-Timelines') === '1');
  if (currentDevice === device && localGate.open) {
    renderStatus(); await loadMessages();
  }
}

async function authenticatedFetch(resource, options = {}) {
  if (!localGate.open) throw new DOMException('Ferry is locked.', 'AbortError');
  const url = new URL(resource, location.origin);
  if (url.origin !== location.origin || !url.pathname.startsWith("/api/v1/") || url.pathname + url.search !== resource || url.hash) {
    throw new Error("Invalid Ferry API path.");
  }
  const headers = new Headers(options.headers);
  headers.set("Authorization", `Bearer ${deviceToken}`);
  const scoped = timelines.route(url), identity = authController.signal;
  // Background metadata is a cancellable read even though it carries a POST body.
  const write = options.method && !['GET', 'HEAD'].includes(options.method) && !url.pathname.endsWith('/link-preview') ? Symbol() : null;
  if (write) activeWrites.add(write);
  try {
    const {transport = fetch, ...request} = options;
    const response = await transport(url.href, { ...request, headers, mode: "same-origin", redirect: "error" });
    if (scoped && response.status === 404 && !identity.aborted && !options.signal?.aborted) {
      const error = await responseError(response.clone());
      if (error.code === 'timeline_not_found' && !identity.aborted && !options.signal?.aborted) timelines.contentMissing();
    }
    return response;
  } finally { if (write) activeWrites.delete(write); }
}

async function readSearchJSON(path, signal) {
  const response = await authenticatedFetch(path, {cache: "no-store", signal});
  // A late 401 for an abandoned query must not disconnect a new session.
  signal.throwIfAborted();
  if (!timelines.ready) throw new DOMException('Timeline unavailable.', 'AbortError');
  if (response.status === 401) showAccess("This device is no longer connected.");
  if (!response.ok) throw await responseError(response);
  const page = await response.json();
  signal.throwIfAborted();
  return page;
}

function readCurrentOriginals(path, signal) {
  return timelineEdits.read(() => readSearchJSON(path, signal), signal);
}

function staleSearchHit(m) {
  // A file-menu edit does not change the filename or the search match.
  return retracted.has(m.id) || m.kind === 'text' && Math.max(editVersion(rendered.get(m.id)?.message), timelineEdits.floor(m.id)) > editVersion(m);
}

async function openSearchMessage(id, sequence, signal) {
  const hit = messageSearch.row(id);
  try { await openTimelineOriginal(id, sequence, signal, () => hit && messageSearch.row(id) === hit, editVersion(hit?.message)); }
  catch (error) {
    if (error.name === 'NotFoundError') messageSearch.invalidate(id);
    throw error;
  }
}

async function openFavoriteMessage(id, sequence, signal = authController.signal) {
  if (activeView !== 'favorites' || signal.aborted) return;
  if (!pager.liveOnly && rendered.has(id)) return focusTimelineMessage(id);
  return openTimelineOriginal(id, sequence, signal, () => activeView === 'favorites' && favorites.has(id));
}

async function openTimelineOriginal(id, sequence, signal, admitted, minVersion = 0) {
  if (pager.opening) throw new Error('The timeline is still opening. Try again.');
  if (!Number.isSafeInteger(sequence) || sequence <= 0) throw new Error('Invalid message position.');
  // Re-read this exact creation position: a hit may predate a recall or edit,
  // or be outside the loaded timeline. This read never advances poll cursors.
  const unavailable = () => new DOMException('This message is no longer available.', 'NotFoundError');
  const visit = confirmationVisit;
  const current = () => {
    signal.throwIfAborted();
    if (visit !== confirmationVisit) throw new DOMException('View changed. Open the message again.', 'AbortError');
    if (!admitted() || retracted.has(id)) throw unavailable();
  };
  const page = await timelineEdits.read(async () => {
    current();
    const p = await readSearchJSON(pager.originalPath(sequence), signal); current();
    if (!Array.isArray(p?.messages) || p.messages.length > 1 || (p.messages.length && !validSearchMessage(p.messages[0]))) {
      throw new Error('Invalid timeline response. Try again.');
    }
    if (p.messages[0]?.id !== id || p.messages[0].sequence !== sequence) throw unavailable();
    return p;
  }, signal);
  current(); timelineEdits.commit(page);
  // Filter hits contain no interactive markup. Never patch a stale original
  // with that partial snapshot merely to make its edit version look current.
  if (editVersion(page.messages[0]) < minVersion) throw new Error('The message changed. Try opening it again.');
  renderMessage(page.messages[0]);
  senderRuns.refresh(); // Settle run spacing before measuring or scrolling.
  focusTimelineMessage(id);
}

// The play bar's Go to message: the chat at the playing original, loading it first if needed.
async function openPlayingMessage(message, signal) {
  if (!pager.liveOnly && rendered.has(message.id)) return focusTimelineMessage(message.id);
  return openTimelineOriginal(message.id, message.sequence, signal, () => true);
}

function focusTimelineMessage(id) {
  const article = rendered.get(id)?.article;
  if (!article) return;
  touchY = null; restoreChatPosition = null;
  resetTimelineFilter();
  selectView("timeline");
  batches.reveal(article);
  article.focus({preventScroll: true});
  article.scrollIntoView({block: 'center', behavior: 'instant'});
  historyMotion.sync(); // Jump to this original, not to an older page.
}

// The quote block of a reply. The server resolves reply_to on every read; a
// recalled or expired original arrives as {id, available:false}.
// A reply to a whole send carries group_count; once fewer than two of its files
// remain, the group it quoted no longer exists and the quote is unavailable too.
function replyQuoteBlock(ref) {
  const live = ref?.available === true && Number.isSafeInteger(ref.sequence) && ref.sequence > 0 && ['text','file'].includes(ref.kind) &&
    (ref.group_count === undefined || ref.kind === 'file' && Number.isSafeInteger(ref.group_count) && ref.group_count >= 2);
  const block = document.createElement(live ? 'button' : 'div');
  block.className = 'reply-ref';
  if (typeof ref?.id === 'string') block.dataset.replyId = ref.id;
  if (!live) {
    block.classList.add('is-unavailable');
    block.textContent = 'Original message unavailable';
    return block;
  }
  block.type = 'button';
  const sender = document.createElement('span'), excerpt = document.createElement('span');
  sender.className = 'reply-ref-sender'; excerpt.className = 'reply-ref-excerpt';
  sender.textContent = replySender(ref); excerpt.textContent = replyExcerpt(ref);
  block.append(sender, excerpt);
  const group = ref.group_count !== undefined;
  if (group) block.dataset.groupCount = ref.group_count;
  block.setAttribute('aria-label', `Go to original ${group ? 'group' : 'message'} from ${sender.textContent}: ${excerpt.textContent.slice(0, 80)}`);
  block.addEventListener('click', () => void openQuotedMessage({...ref, group_count: group ? Number(block.dataset.groupCount) : undefined}));
  return block;
}

// A recalled or expired file leaves its send: shrink the quotes of that group
// whose first file is mounted here (the server's count is current on any reload).
function shrinkGroupQuotes(batch) {
  if (!batch) return;
  for (const block of document.querySelectorAll('.reply-ref[data-group-count]')) {
    const first = rendered.get(block.dataset.replyId)?.message;
    if (first?.batch_id !== batch) continue;
    const ref = {...first, available: true, group_count: Number(block.dataset.groupCount) - 1};
    const focused = block === document.activeElement, next = replyQuoteBlock(ref);
    block.replaceWith(next);
    if (focused) (next.matches('button') ? next : next.closest('article'))?.focus({preventScroll: true});
  }
}

// Every mounted quote of this original, in the chat and in result lists.
function replyBlocks(id) {
  return [...document.querySelectorAll('.reply-ref')].filter(block => block.dataset.replyId === id);
}

function markReplyUnavailable(id) {
  for (const block of replyBlocks(id)) {
    if (block.classList.contains('is-unavailable')) continue;
    const focused = block === document.activeElement;
    const next = replyQuoteBlock({id, available: false});
    block.replaceWith(next);
    if (focused) next.closest('article')?.focus({preventScroll: true});
  }
}

function refreshReplyQuotes(original) {
  for (const block of replyBlocks(original.id)) {
    const excerpt = block.querySelector('.reply-ref-excerpt');
    if (excerpt && original.kind === 'text') excerpt.textContent = replyExcerpt(original);
  }
}

// Reuses Search/Favorites' jump: the original may be older than the loaded page.
async function openQuotedMessage(ref) {
  const signal = authController.signal, generation = authGeneration;
  if (!currentDevice || signal.aborted) return;
  if (retracted.has(ref.id)) return markReplyUnavailable(ref.id);
  try {
    if (!pager.liveOnly && rendered.has(ref.id)) focusTimelineMessage(ref.id);
    else await openTimelineOriginal(ref.id, ref.sequence, signal, () => true);
  } catch (error) {
    if (signal.aborted || generation !== authGeneration || error.name === 'AbortError') return;
    if (error.name === 'NotFoundError') return markReplyUnavailable(ref.id);
    sendError = error.message; renderStatus();
    return;
  }
  const article = rendered.get(ref.id)?.article;
  if (!article) return;
  // A quoted send highlights its group, when the timeline shows one.
  const target = ref.group_count >= 2 && article.closest('details.file-batch') || article;
  target.classList.remove('jump-highlight');
  void target.offsetWidth; // Restart the animation on a repeated jump.
  target.classList.add('jump-highlight');
  target.addEventListener('animationend', () => target.classList.remove('jump-highlight'), {once: true});
}

async function putFavorite(id, favorite, signal) {
  const response = await authenticatedFetch(`/api/v1/messages/${encodeURIComponent(id)}/favorite`, {
    method: "PUT", headers: {"Content-Type": "application/json"}, body: JSON.stringify({favorite}), signal,
  });
  signal.throwIfAborted();
  if (response.status === 401) showAccess("This device is no longer connected.");
  if (!response.ok) {
    const error = await responseError(response);
    signal.throwIfAborted();
    if (response.status === 404 && error.code === "not_found") removeMessage(id);
    throw error;
  }
  return response.json();
}

function setStatus(message, error = false) {
  statusElement.textContent = message;
  statusElement.classList.toggle("error", error);
}

function renderStatus() {
  const error = attachmentError || sendError || storageError || connectionError;
  setStatus(uploadState ? '' : sendProgress || error || activityStatus || sendResult, !sendProgress && Boolean(error));
  renderUpload();
}

// Progress is the bytes of the whole queue this Send locked, not of one file.
function renderUpload() {
  const upload = uploadState;
  sendProgressBox.hidden = !upload;
  if (!upload) return;
  const label = `Sending ${upload.index + 1} of ${upload.total}: ${upload.name}`;
  if (sendProgressLabel.textContent !== label) sendProgressLabel.textContent = label;
  const part = upload.bytes ? Math.min(1, (upload.sent + upload.loaded) / upload.bytes) : 0;
  sendProgressBar.value = part; sendProgressPercent.textContent = `${Math.floor(part * 100)}%`;
  sendCancelButton.disabled = Boolean(sendCancel?.signal.aborted);
}
sendCancelButton.addEventListener('click', () => {
  if (!sendCancel || sendCancel.signal.aborted) return;
  sendCancel.abort(); renderUpload();
});

function releasePreview() {
  if (!previewURL) return;
  if (!voicePreview.hidden) {
    voicePreview.pause(); voicePreview.removeAttribute('src'); voicePreview.load(); voicePreview.hidden = true;
  }
  const image = previewChip.querySelector(".file-preview");
  image.onerror = null;
  image.removeAttribute("src");
  previewChip.classList.remove("is-image");
  URL.revokeObjectURL(previewURL);
  previewURL = "";
}

function updatePreview(chip) {
  if (previewChip === chip) return;
  releasePreview();
  previewChip = chip;
  const file = queuedFiles.get(chip);
  if (file && voiceFiles.has(file)) {
    previewURL = URL.createObjectURL(file); voicePreview.src = previewURL; voicePreview.hidden = false;
    return;
  }
  if (!file || !canPreviewImage(file.type, file.size)) return;
  const image = chip.querySelector(".file-preview");
  previewURL = URL.createObjectURL(file);
  image.onerror = () => {
    if (previewChip === chip && image.currentSrc === previewURL) releasePreview();
  };
  image.src = previewURL;
  chip.classList.add("is-image");
}

function updateComposer() {
  voice.check();
  const count = attachmentQueue.childElementCount;
  composer.classList.toggle('is-recording', voice.busy);
  document.getElementById('voice-record').disabled = !voiceSession();
  attachmentQueue.hidden = !count;
  composer.classList.toggle("has-attachment", count > 0);
  syncFilterDisabled();
  composerControls.disabled = Boolean(sendProgress) || !timelines.ready || messagesElement.hidden;
  textInput.disabled = (count > 0 && localAI.ordinary) || voice.busy;
  attachButton.disabled = interactions.attachmentsLocked;
  for (const button of attachmentQueue.querySelectorAll('.remove-file')) button.disabled = interactions.attachmentsLocked;
  sendButton.disabled = Boolean(sendProgress) || voice.busy || (!count && !textInput.value.trim());
  conversationElement.classList.toggle('interactive-chat', !localAI.ordinary);
  expiryComposer.sync(!localAI.ordinary || selectingMessages);
  interactions.sync(); agentProgress.sync();
  conversationElement.classList.toggle('has-reply-quote', !!interactions.quoteDraft);
  updatePreview(count === 1 && currentDevice && timelines.ready && !sendProgress && !voice.busy && activeView === 'timeline' && chatVisible() && !document.hidden ? attachmentQueue.firstElementChild : null);
}

function resizeComposer() {
  textInput.style.height = "auto";
  textInput.style.height = `${Math.min(textInput.scrollHeight, 180)}px`;
}

function formatSize(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function editVersion(message) {
  return Number.isSafeInteger(message?.edit_sequence) && message.edit_sequence > 0 ? message.edit_sequence : 0;
}

function receiveEdit(message, creationCursor = Infinity) {
  const fileMenu = message.kind === 'file' && message.agent === true;
  if ((!fileMenu && !(message.kind === 'text' && typeof message.text === 'string')) || !editVersion(message) || retracted.has(message.id)) return;
  const row = rendered.get(message.id);
  if (!row) {
    if (timelineEdits.observe(message, creationCursor)) {
      if (!fileMenu) FerryLinkPreview.forget(message.id);
      favorites.updateRow(message.id, message);
      if (!fileMenu) {
        messageSearch.invalidate(message.id, editVersion(message)); timelineFilter.invalidate(message.id, editVersion(message));
      }
    }
  } else if (row.message.kind === message.kind && editVersion(message) > editVersion(row.message)) {
    if (fileMenu) {
      if (row.message.agent !== true) return;
      // Only the keyboard is mutable, not the original file, player or batch.
      row.message = {...row.message, edit_sequence:editVersion(message), edited_by:message.edited_by, reply_markup:message.reply_markup};
      interactions.markup(row); favorites.updateRow(message.id);
    } else {
      displayTextVersion(row, message);
      if (editor?.row === row) refreshEditor();
    }
  }
}

// Shared by message rows and active result views. Pass the original message text,
// not a truncated search snippet: the server authorizes the exact source token.
function renderPreviewText(body, message) {
  renderMessageLinks(body, message, localAI.ordinary ? preferences : {links:'address'}, async (url, signal) => {
    const response = await authenticatedFetch(`/api/v1/messages/${encodeURIComponent(message.id)}/link-preview`, {
      method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({url}), cache: 'no-store', signal,
    });
    signal.throwIfAborted();
    if (response.status === 401) showAccess('This device is no longer connected.');
    return response;
  });
  // Progressive display only, after Ferry has applied its address-only policy.
  if (!localAI.ordinary && message.kind === 'text' && message.agent === true) {
    body.querySelector('.message-text').formatAnswer?.(message.text);
  }
}

function displayTextVersion(row, version) {
  const {article} = row;
  if (editVersion(row.message) < editVersion(version)) FerryLinkPreview.forget(row.message.id);
  messageSearch.invalidate(row.message.id, editVersion(version));
  timelineFilter.invalidate(row.message.id, editVersion(version));
  row.message = {...row.message, text: version.text, edit_sequence: editVersion(version), edited_by: version.edited_by || "",
    reply_markup:version.reply_markup};
  favorites.updateRow(row.message.id);
  paintTextMessage(article, row.message);
  refreshReplyQuotes(row.message);
  // Search and Favorites deliberately use only paintTextMessage. Only trusted
  // assistant metadata is eligible; neither text nor the sender name is markup.
  interactions.markup(row);
  article.querySelector(".recall-choice").setAttribute("aria-label", `Select message from ${row.message.sender_name}: ${version.text.slice(0, 80)}`);
}

function paintTextMessage(article, version) {
  renderPreviewText(article.querySelector('.message-body'), version);
  const marker = article.querySelector(".edited-by");
  marker.hidden = !editVersion(version);
  marker.textContent = marker.hidden ? '' : 'Edited';
  marker.title = !marker.hidden && version.edited_by ? `Edited by ${version.edited_by}` : '';
  if (marker.title) {
    const detail = document.createElement('span');
    detail.className = 'sr-only';
    detail.textContent = ` by ${version.edited_by}`;
    marker.append(detail);
  }
}

// Only presentation is shared. Each surface wires its own applicable actions.
function messageFrame(message) {
  const article = document.createElement("article");
  article.className = "message";
  article.classList.toggle("is-current-device", message.is_current_device === true);
  article.dataset.messageId = message.id;

  const body = document.createElement("div");
  body.className = "message-body";
  const head = document.createElement("div");
  head.className = "message-head";
  const sourceIcon = document.createElement("span");
  sourceIcon.className = "message-source-icon";
  sourceIcon.append(createDeviceIcon(message.sender_kind));
  sourceIcon.title = message.sender_name || 'Unknown device';
  const sender = document.createElement("span");
  sender.className = "sender sr-only";
  sender.textContent = sourceIcon.title;
  sourceIcon.append(sender);
  const time = document.createElement("time");
  time.className = "time";
  time.dateTime = message.created_at;
  time.textContent = new Date(message.created_at).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  time.title = new Date(message.created_at).toLocaleString();
  if (message.agent === true) {
    const label = document.createElement('span'); label.textContent = 'Agent'; head.append(label);
  }
  head.append(sourceIcon, time);
  expiryBadges.attach(time, message.expires_at);
  attachTagPills(head, message);
  if (message.kind === 'text') {
    if (message.reply_to) body.append(replyQuoteBlock(message.reply_to));
    const text = document.createElement(message.agent === true ? 'ferry-agent-text' : 'p');
    text.className = 'message-text';
    body.append(text);
    const marker = document.createElement('span');
    marker.className = 'edited-by';
    time.before(marker);
  } else if (message.kind === 'file') displayFile(body, message);
  article.append(head, body);
  return {article, message, head, body};
}

function renderMessage(message) {
  if (retracted.has(message.id)) return;
  senderRuns.note(message);
  if (rendered.has(message.id)) { receiveEdit(message); return; }
  welcome.hidden = true;
  const row = messageFrame(message);
  const {article, head, body} = row;
  article.tabIndex = 0;
  article.setAttribute('aria-describedby', 'message-actions-hint');
  article.setAttribute('aria-keyshortcuts', 'Enter Shift+F10');
  const actions = document.createElement("div");
  actions.className = "message-actions";
  actions.hidden = true;
  actions.setAttribute('role', 'group');
  actions.setAttribute('aria-label', 'Message actions');
  if (message.kind === "text") {
    const edit = actionButton("Edit", ACTION_ICON_PATHS.edit);
    edit.classList.add("edit-action");
    edit.addEventListener("click", () => openEditor(row));
    actions.append(edit, copyControl(row));
  } else if (message.kind === "file") {
    const save = actionButton("Save file", ACTION_ICON_PATHS.save);
    save.addEventListener("click", () => downloadMessageFile(message, article));
    actions.append(save);
  } else {
    return;
  }

  const choice = document.createElement("input");
  choice.type = "checkbox";
  choice.className = "recall-choice";
  choice.disabled = recallingSelection;
  if (message.kind === "file") choice.setAttribute("aria-label", `Select message from ${message.sender_name}: ${message.file.name}`);
  if (article.classList.contains('is-current-device')) head.append(choice);
  else head.prepend(choice);
  const star = actionButton("Add to favorites", ACTION_ICON_PATHS.favorite);
  star.classList.add("favorite-action");
  star.addEventListener("click", () => { if (chatVisible()) void favorites.toggle(row, star); });
  actions.append(star, messageTags.menuItem(() => [{id: message.id, article}], () => chatVisible() && rendered.get(message.id) === row), retractControl(row));
  article.append(actions);
  rendered.set(message.id, row);
  timelineEdits.forget(message.id); // The mounted row now holds the confirmed version.
  if (message.kind === "text") displayTextVersion(row, message);
  else {
    if (message.agent === true) interactions.markup(row);
    favorites.updateRow(message.id);
  }
  batches.add(row);
  if (message.agent === true) agentProgress.decorate(row);
  if (rendered.size === 1) renderRecallToolbar();
}

function removeMessage(id) {
  interactions.remove(id);
  markReplyUnavailable(id);
  if (!retracted.has(id)) shrinkGroupQuotes(rendered.get(id)?.message.batch_id);
  FerryLinkPreview.forget(id); FerryMedia.forget(id);
  messageSearch.invalidate(id); timelineFilter.invalidate(id);
  retracted.add(id);
  favorites.forget(id); messageTags.forget(id);
  timelineEdits.forget(id);
  const article = rendered.get(id)?.article;
  if (article) imageGallery?.removed(rendered.get(id).body);
  const restoreFocus = article?.contains(document.activeElement);
  contextActions.removed(article);
  let recovered;
  if (editor?.row.message.id === id) {
    recovered = recoverRecalledEdit(editor);
    closeEditor();
    sendError = 'The message you were editing was recalled.';
    renderStatus();
  }
  for (const figure of article?.querySelectorAll("figure") || []) disposeFigure(figure);
  article?.remove();
  if (article) batches.removed(rendered.get(id));
  if (!rendered.delete(id)) return;
  if (!recallingSelection && article?.querySelector(".recall-failure")) setRecallResult();
  welcome.hidden = messagesElement.hidden || rendered.size !== 0 || !!pager.before || pager.paused;
  if (!rendered.size && selectingMessages && !recallingSelection) resetMessageSelection();
  else renderRecallToolbar();
  if (restoreFocus && activeView === 'timeline') {
    if (recovered) recovered.focus();
    else (selectingMessages ? cancelSelectionButton : rendered.size ? chatMenu.button : textInput).focus({preventScroll: true});
  }
}

function openEditor(row) {
  if (!chatVisible() || editor || !currentDevice || !supportsEdit || selectingMessages || row.message.kind !== "text" || rendered.get(row.message.id) !== row) return;
  const form = document.querySelector("#message-editor-template").content.firstElementChild.cloneNode(true);
  const input = form.querySelector("textarea");
  const e = editor = {row, form, input, base: editVersion(row.message), baseText: row.message.text, generation: authGeneration,
    request: null, conflict: false, note: "", save: form.querySelector(".edit-save"), cancel: form.querySelector(".edit-cancel"),
    rebase: form.querySelector(".edit-rebase"), status: form.querySelector(".edit-status"), latest: form.querySelector(".edit-latest")};
  input.value = row.message.text;
  e.cancel.addEventListener("click", () => { if (editor === e && !e.request) closeEditor(true); });
  form.addEventListener("keydown", event => {
    if (event.key === "Escape" && !event.isComposing && !e.request && editor === e) { event.preventDefault(); closeEditor(true); }
  });
  e.rebase.addEventListener("click", () => {
    if (editor !== e || e.request || editVersion(row.message) <= e.base) return;
    // This separate user action acknowledges the displayed revision. It does
    // not publish anything; Save must still compare against this exact base.
    e.base = editVersion(row.message); e.baseText = row.message.text;
    e.conflict = false;
    e.note = "Your draft is unchanged. Choose Save to publish it against this version.";
    refreshEditor();
    input.focus();
  });
  input.addEventListener("input", () => { e.note = ""; refreshEditor(); });
  form.addEventListener("submit", event => { event.preventDefault(); saveEdit(e); });
  row.article.append(form);
  messagesElement.classList.add("is-editing");
  renderRecallToolbar();
  refreshEditor();
  input.focus();
}

function refreshEditor() {
  const e = editor;
  if (!e) return;
  const latest = e.row.message;
  const newer = editVersion(latest) > e.base;
  const conflict = newer || e.conflict;
  const busy = Boolean(e.request);
  e.input.readOnly = busy;
  e.cancel.disabled = busy;
  e.save.disabled = busy || !supportsEdit || conflict || !e.input.value.trim() || e.input.value === latest.text;
  e.rebase.hidden = !supportsEdit || !newer || busy;
  e.latest.hidden = !newer || busy;
  const posted = e.latest.querySelector("p");
  if (newer && posted.textContent !== latest.text) posted.textContent = latest.text;
  const note = busy ? "Saving…" : !supportsEdit ? "This server does not support editing." :
    newer ? "The posted text changed. Review the latest version before saving your draft." :
    e.conflict ? "The posted text changed. Waiting for the latest version; your draft is unchanged." : e.note;
  if (note !== e.status.textContent) e.status.textContent = note;
}

function closeEditor(restoreFocus = false) {
  const e = editor;
  if (!e) return;
  editor = null;
  e.request?.abort();
  const hadFocus = e.form.contains(document.activeElement) || document.activeElement === document.body;
  e.form.remove();
  messagesElement.classList.remove("is-editing");
  renderRecallToolbar();
  if (restoreFocus && hadFocus && activeView === "timeline") e.row.article.focus({preventScroll: true});
}

async function saveEdit(e) {
  const {row} = e;
  const id = row.message.id;
  const current = () => e === editor && e.generation === authGeneration && rendered.get(id) === row;
  if (!current() || e.request || !supportsEdit || e.conflict || editVersion(row.message) !== e.base ||
      !e.input.value.trim() || e.input.value === row.message.text) return;
  e.request = new AbortController();
  refreshEditor();
  try {
    const response = await authenticatedFetch(`/api/v1/messages/${id}/text`, {
      method: "PUT", headers: {"Content-Type": "application/json"}, signal: e.request.signal,
      body: JSON.stringify({text: e.input.value, expected_edit_sequence: e.base}),
    });
    if (!current()) return;
    if (response.status === 401) { showAccess("This device is no longer connected."); return; }
    if (!response.ok) {
      const error = await responseError(response);
      if (!current()) return;
      if (response.status === 409 && error.code === "edit_conflict") {
        e.conflict = true;
        void loadMessages();
        return;
      }
      if (response.status === 404 && error.code === "not_found") { removeMessage(id); return; }
      throw error;
    }
    const saved = await response.json();
    if (!current()) return;
    if (saved.id !== id || saved.kind !== "text" || typeof saved.text !== "string" || editVersion(saved) <= e.base) {
      throw new Error("The server did not confirm a new version");
    }
    receiveEdit(saved);
    // A newer poll can win even against a successful save response. Leave the
    // draft open for review in that case; never redraw the older response.
    if (editVersion(row.message) === editVersion(saved)) closeEditor(true);
  } catch (error) {
    if (current()) e.note = `Could not confirm the edit: ${error.message}`;
  } finally {
    if (current()) { e.request = null; refreshEditor(); }
  }
}

async function recallMessage(id, signal = authController.signal) {
  const generation = authGeneration;
  const response = await authenticatedFetch(`/api/v1/messages/${id}`, {method: 'DELETE', signal});
  if (generation !== authGeneration) return;
  signal.throwIfAborted();
  if (response.status === 401) { showAccess("This device is no longer connected."); return; }
  if (!response.ok) {
    const error = await responseError(response);
    if (generation !== authGeneration) return;
    signal.throwIfAborted();
    if (response.status !== 404 || error.code !== 'not_found') throw error;
  } else {
    const ack = await response.json();
    if (generation !== authGeneration) return;
    signal.throwIfAborted();
    if (ack?.retracted_id !== id) throw new Error('The server did not confirm this recall.');
  }
  removeMessage(id);
}

function retractControl(row) {
  const {id} = row.message, button = actionButton("Delete", ACTION_ICON_PATHS.recall);
  button.addEventListener("click", async () => {
    const scope = confirmationScope(row.article), message = row.message, generation = authGeneration;
    const eligible = () => scope && confirmationScope(row.article) === scope && !selectingMessages && !button.disabled &&
      rendered.get(id) === row && row.message === message && !retracted.has(id);
    if (!eligible() || await requestConfirmation({title: 'Delete message?',
      message: 'This removes the message from all devices. Copies, downloads and backups outside Ferry will remain.',
      action: 'Delete message', destructive: true, returnFocus: row.article}) !== true || !eligible()) return;
    button.disabled = true;
    setRecallResult();
    setActionLabel(button, "Recalling…");
    renderRecallToolbar();
    try {
      await recallMessage(id);
      if (generation !== authGeneration) return;
      sendError = "";
      renderStatus();
    } catch (error) {
      if (generation !== authGeneration || error.name === "AbortError") return;
      sendError = `Could not recall message: ${error.message}`;
      renderStatus();
    } finally {
      button.disabled = false;
      setActionLabel(button, "Delete");
      renderRecallToolbar();
    }
  });
  return button;
}

function setRecallResult(message = "", error = false) {
  recallResult.textContent = message;
  recallResult.classList.toggle("error", error);
}

function checkedMessages() {
  return messagesElement.querySelectorAll(".recall-choice:checked");
}

function renderRecallToolbar() {
  updateComposer();
  recallToolbar.classList.toggle('is-filtered', messagesElement.hidden);
  recallToolbar.classList.toggle('is-selecting', selectingMessages);
  messagesElement.classList.toggle("is-selecting", selectingMessages);
  if (selectingMessages) { FerryMedia.check(); batches.syncSelection(); }
  const clear = document.querySelector('#clear-history');
  clear.hidden = messagesElement.hidden || !timelines.managed || selectingMessages;
  clear.disabled = messagesElement.hidden || Boolean(editor);
  recallToolbar.hidden = !timelines.ready;
  recallResult.hidden = messagesElement.hidden;
  selectMessagesButton.hidden = messagesElement.hidden || selectingMessages || !rendered.size;
  selectMessagesButton.disabled = Boolean(editor || messagesElement.querySelector(".message-action:not(.favorite-action):disabled"));
  // Selection mode keeps only its own controls in the bar.
  // Favorites and Search don't apply to a filter's results or a selection.
  favoritesButton.hidden = searchButton.hidden = selectingMessages || messagesElement.hidden;
  autoCleanup.sync(!messagesElement.hidden && timelines.managed && !selectingMessages, selectingMessages);
  chatMenu.sync();
  selectionCount.hidden = cancelSelectionButton.hidden = recallSelectedButton.hidden = !selectingMessages;
  if (!selectingMessages) return;
  const count = checkedMessages().length;
  selectionCount.textContent = `${count} selected`;
  cancelSelectionButton.disabled = recallingSelection;
  recallSelectedButton.disabled = recallingSelection || !count;
  recallSelectedButton.textContent = recallingSelection ? "Deleting…" : "Delete";
}

function resetMessageSelection() {
  contextActions.close();
  selectingMessages = false;
  recallingSelection = false;
  for (const choice of messagesElement.querySelectorAll(".recall-choice:checked, .recall-choice:disabled")) {
    choice.checked = choice.disabled = false;
  }
  batches.syncSelection();
  for (const failure of messagesElement.querySelectorAll(".recall-failure")) failure.remove();
  setRecallResult();
  renderRecallToolbar();
}

selectMessagesButton.addEventListener('click', () => {
  if (!chatVisible() || selectMessagesButton.disabled || selectMessagesButton.hidden) return;
  contextActions.close();
  selectingMessages = true;
  setRecallResult();
  renderRecallToolbar();
  cancelSelectionButton.focus({preventScroll: true});
});
function cancelMessageSelection() {
  resetMessageSelection();
  chatMenu.button.focus({preventScroll: true});
}
cancelSelectionButton.addEventListener('click', cancelMessageSelection);
conversationElement.addEventListener('keydown', event => {
  if (event.key === 'Escape' && !event.defaultPrevented && selectingMessages && !recallingSelection && !composerShell.contains(event.target)) {
    event.preventDefault(); cancelMessageSelection();
  }
});

// In selection mode a click anywhere on the row chooses it, even on a file
// card or image. Native checkbox activation (including Space) stays native.
messagesElement.addEventListener("click", (event) => {
  const row = event.target.closest(".message");
  if (!selectingMessages || !row || event.target.matches('.recall-choice')) return;
  event.preventDefault();
  event.stopPropagation();
  row.querySelector(".recall-choice").click();
}, true);
messagesElement.addEventListener("change", (event) => {
  if (!event.target.matches(".recall-choice")) return;
  event.target.closest(".message").querySelector(".recall-failure")?.remove();
  setRecallResult();
  renderRecallToolbar();
});

recallSelectedButton.addEventListener("click", async () => {
  const visit = confirmationScope(recallSelectedButton), generation = authGeneration;
  if (!visit || !selectingMessages || recallingSelection) return;
  // Freeze IDs, not row positions. A poll or selection change while the
  // dialog is open can make even an unchanged count describe different items.
  const selectedIDs = () => Array.from(checkedMessages(), choice => choice.closest('.message').dataset.messageId);
  const ids = selectedIDs();
  if (!ids.length) return;
  const scope = `${ids.length} selected ${ids.length === 1 ? 'message' : 'messages'}`;
  if (await requestConfirmation({title: 'Delete selected messages?',
    message: `This removes ${scope} from all devices. Copies, downloads and backups outside Ferry will remain.`,
    action: 'Delete selected', destructive: true}) !== true || confirmationScope(recallSelectedButton) !== visit ||
    !selectingMessages || recallingSelection) return;
  const stillSelected = new Set(selectedIDs());
  if (ids.length !== stillSelected.size || !ids.every(id => stillSelected.has(id) && rendered.has(id))) return;
  recallingSelection = true;
  for (const choice of messagesElement.querySelectorAll(".recall-choice")) choice.disabled = true;
  setRecallResult();
  renderRecallToolbar();
  for (const id of ids) {
    if (!rendered.has(id)) continue;
    try {
      await recallMessage(id);
    } catch (error) {
      if (generation !== authGeneration) return;
      const row = messagesElement.querySelector(`[data-message-id="${id}"]`);
      if (row) {
        batches.reveal(row);
        const failure = row.querySelector(".recall-failure") || document.createElement("span");
        failure.className = "recall-failure";
        failure.textContent = `Recall failed: ${error.message}`;
        row.append(failure);
      }
    }
    if (generation !== authGeneration) return;
  }
  // A poll may already have removed a failed row. Only remaining checked
  // rows still need attention; retry never includes successes or new arrivals.
  const failed = checkedMessages().length;
  recallingSelection = false;
  if (failed) {
    for (const choice of messagesElement.querySelectorAll(".recall-choice")) choice.disabled = false;
  } else {
    resetMessageSelection();
  }
  setRecallResult(`Recalled ${ids.length - failed} of ${ids.length}.${failed ? ` ${failed} failed.` : ""}`, failed > 0);
  renderRecallToolbar();
  if (activeView === "timeline" && document.activeElement === document.body) {
    const next = failed ? recallSelectedButton : (rendered.size ? chatMenu.button : textInput);
    next.focus({ preventScroll: true });
  }
});

function canPreviewImage(type, size) {
  return typeof type === "string" && type.startsWith("image/") &&
    Number.isSafeInteger(size) && size > 0 && size <= MAX_IMAGE_PREVIEW_BYTES;
}

function messageFilePath(message) {
  const path = `/api/v1/files/${message.id}`;
  if (!/^[a-f0-9]{32}$/.test(message.id) || message.file.download_url !== path) throw new Error("Invalid Ferry file path.");
  return path;
}

function fileCard(message, mediaKind = null) {
  const link = document.createElement("button");
  link.className = "file-card";
  link.type = "button";
  link.addEventListener("click", (event) => {
    event.preventDefault();
    downloadMessageFile(message, link);
  });
  const icon = document.createElement("span");
  icon.className = "file-icon";
  if (mediaKind) icon.append(createIcon([mediaKind === 'video' ? FerryExport.videoIconPath : FerryExport.audioIconPath], 'device-icon'));
  else icon.textContent = "FILE";
  const copy = document.createElement("span");
  copy.className = "file-copy";
  const title = document.createElement("div");
  title.className = "file-title";
  title.textContent = message.file.name;
  const meta = document.createElement("div");
  meta.className = "file-meta";
  meta.textContent = formatSize(message.file.size);
  copy.append(title, meta);
  link.append(icon, copy);
  if (mediaKind === 'video') {
    link.title = `Download ${message.file.name}`;
    link.setAttribute('aria-label', link.title);
    link.append(createIcon(ACTION_ICON_PATHS.save, 'file-download-icon'));
  }
  return link;
}

// The bytes need the device token, so an <img src> pointing at the download URL
// would come back 401. Release the fetch, viewer and URL with their owning figure.
function disposeFigure(figure) {
  coveredFigures.delete(figure);
  pendingImages.delete(figure);
  imageObserver.unobserve(figure);
  imageRequests.get(figure)?.abort();
  const url = messageImages.get(figure);
  if (url) {
    imageGallery?.removed(figure.closest('.message-body'));
    URL.revokeObjectURL(url);
    messageImages.delete(figure);
  }
}

function displayFile(body, message) {
  const old = body.querySelector('figure');
  if (old) disposeFigure(old);
  body.classList.remove('has-image');
  body.replaceChildren();
  function preview(manual) {
    body.classList.add('has-image');
    const figure = imageAttachment(message);
    body.replaceChildren(figure);
    if (manual) void loadMessageImage(figure);
    else imageObserver.observe(figure);
  }
  const eligible = canPreviewImage(message.file.media_type, message.file.size);
  if (eligible) galleryFiles.set(body, message);
  if (eligible && preferences.images === 'auto') return preview(false);
  const kind = FerryMedia.kind(message.file);
  body.append(fileCard(message, kind));
  if (kind) body.append(FerryMedia.player(message, kind));
  if (eligible) {
    const tap = document.createElement('button');
    tap.className = 'secondary preview-image'; tap.type = 'button'; tap.textContent = 'Preview image';
    tap.addEventListener('click', () => preview(true));
    body.append(tap);
  }
}

function imageAttachment(message) {
  const figure = document.createElement("figure");
  figure.className = "message-image is-loading";
  figure.setAttribute("aria-busy", "true");
  const image = document.createElement("img");
  image.alt = message.file.name;
  image.decoding = "async";
  figure.append(image);
  pendingImages.set(figure, message);
  return figure;
}

// The observer fires once per figure, so an image whose request died without
// an answer has to be queued again or it stays a loading placeholder for good.
async function loadMessageImage(figure) {
  const message = pendingImages.get(figure);
  if (!message || imageRequests.has(figure) || retracted.has(message.id) || !localGate.open || figure.closest('[hidden]')) return;
  const generation = authGeneration;
  const authSignal = authController.signal;
  const request = new AbortController();
  imageRequests.set(figure, request);
  const abortRequest = () => request.abort();
  authSignal.addEventListener("abort", abortRequest, { once: true });
  // A request to a laptop that went to sleep or a dropped Wi-Fi link can hang
  // with no error at all; give up and offer the file card instead.
  let timedOut = false;
  const timer = setTimeout(() => {
    timedOut = true;
    request.abort();
  }, IMAGE_LOAD_TIMEOUT_MS);
  try {
    const blob = await readImageOriginal(message, request.signal);
    if (generation !== authGeneration) return retryMessageImage(figure);
    request.signal.throwIfAborted();
    if (retracted.has(message.id) || !figure.isConnected || !pendingImages.has(figure)) return;
    const objectURL = URL.createObjectURL(blob);
    messageImages.set(figure, objectURL);
    const image = figure.querySelector("img");
    image.addEventListener("load", () => {
      figure.classList.remove("is-loading");
      figure.removeAttribute("aria-busy");
    }, { once: true });
    image.addEventListener("error", () => fallBackToFileCard(figure, message), { once: true });
    image.tabIndex = 0;
    image.setAttribute('role', 'button');
    image.setAttribute('aria-label', `View or save ${message.file.name}`);
    image.addEventListener('keydown', event => {
      if ((!selectingMessages || !messagesElement.contains(image)) && (event.key === 'Enter' || event.key === ' ')) { event.preventDefault(); image.click(); }
    });
    image.setAttribute('aria-haspopup', 'dialog');
    image.addEventListener('click', () => openMessageGallery(image));
    image.src = objectURL;
  } catch (error) {
    // A reconnect aborts every request in flight; the image loads again once
    // it is on screen under the new connection.
    if (!timedOut && (generation !== authGeneration || request.signal.aborted || error.name === "AbortError")) return retryMessageImage(figure);
    fallBackToFileCard(figure, message);
  } finally {
    clearTimeout(timer);
    imageRequests.delete(figure);
    authSignal.removeEventListener("abort", abortRequest);
  }
}

function resumeUncoveredFigures() {
  if (imageGallery || document.hidden) return;
  for (const figure of coveredFigures) retryMessageImage(figure);
  coveredFigures.clear();
}

function retryMessageImage(figure) {
  if (figure.isConnected && pendingImages.has(figure)) imageObserver.observe(figure);
}

// The bubble tightened its padding for an image; a card needs it back.
function fallBackToFileCard(figure, message) {
  if (!pendingImages.has(figure)) return;
  disposeFigure(figure);
  figure.closest(".message-body")?.classList.remove("has-image");
  figure.replaceWith(fileCard(message));
}

async function readImageOriginal(message, signal) {
  const {size, media_type} = message.file;
  if (!canPreviewImage(media_type, size)) throw new Error('Not an eligible image.');
  const response = await authenticatedFetch(messageFilePath(message), {cache: 'no-store', signal});
  signal.throwIfAborted();
  if (response.status === 401) showAccess('This device is no longer connected.');
  if (response.status !== 200 || !response.headers.get('Content-Type')?.toLowerCase().startsWith('image/')) {
    await response.body?.cancel();
    throw new Error(response.status === 200 ? 'Not an image response.' : `Request failed (${response.status}).`);
  }
  const blob = await boundedPreviewBlob(response, size);
  signal.throwIfAborted();
  if (blob.size !== size) throw new Error('Incomplete image file.');
  return blob;
}

function openMessageGallery(trigger) {
  const root = trigger.closest('#messages, #search-results, #favorites-results, #timeline-filter-results');
  if (!root || document.hidden || !currentDevice || !localGate.open || !trigger.isConnected || trigger.closest('[hidden], details:not([open])') || document.querySelector('.viewer')) return;
  // Result bodies are mounted only after their view admits the original. Never
  // resolve a result through the timeline or expand it through its batch ID.
  const entries = [];
  for (const body of root.querySelectorAll('article.message > .message-body')) {
    const message = galleryFiles.get(body);
    if (message && !retracted.has(message.id) && !body.closest('[hidden], details:not([open])')) entries.push({body, message});
  }
  const initial = entries.findIndex(({body}) => body.contains(trigger));
  if (initial < 0) return;
  // The modal covers the feed. Don't race the gallery with background figure reads.
  for (const request of imageRequests.values()) request.abort();
  imageGallery = showImageGallery({origin: root, entries, initial, trigger, automatic: preferences.images === 'auto',
    cached: ({body}) => messageImages.get(body.querySelector('.message-image')),
    async read(message, controller) {
      const timer = setTimeout(() => controller.abort(new DOMException('Image request timed out.', 'TimeoutError')), IMAGE_LOAD_TIMEOUT_MS);
      try { return await readImageOriginal(message, controller.signal); }
      finally { clearTimeout(timer); }
    },
    onClose() {
      imageGallery = null;
      resumeUncoveredFigures();
      syncLinkPreviews();
    },
  });
  syncLinkPreviews();
}

// Local profile inspection only. It never joins a message gallery.
function openViewer(source, name, trigger) {
  if (!localGate.open || !trigger.isConnected || trigger.closest('[hidden]') || document.querySelector('.viewer')) return;
  const overlay = document.createElement("dialog");
  overlay.className = 'viewer profile-viewer';
  overlay.setAttribute("aria-label", name);
  const image = document.createElement("img");
  image.src = source;
  image.alt = name;
  overlay.append(image);
  const close = document.createElement('button');
  close.className = 'viewer-action'; close.type = 'button'; close.textContent = 'Close';
  overlay.append(close);
  const dismiss = () => {
    overlay.close();
    overlay.remove();
    syncLinkPreviews();
    if (localGate.open && trigger.isConnected && !trigger.closest('[hidden]')) trigger.focus({preventScroll: true});
  };
  overlay.addEventListener('click', dismiss);
  overlay.addEventListener('cancel', event => { event.preventDefault(); dismiss(); });
  document.querySelector('#app-shell').append(overlay);
  overlay.showModal();
  syncLinkPreviews();
}

function actionButton(label, paths) {
  const button = document.createElement("button");
  button.type = "button";
  button.className = "message-action";
  button.append(createIcon(paths, "action-icon"));
  setActionLabel(button, label);
  return button;
}

function setActionLabel(button, label) {
  button.title = label;
  button.setAttribute("aria-label", label);
}

function copyControl(row) {
  const button = actionButton("Copy", ACTION_ICON_PATHS.copy);
  const show = (label, paths) => {
    button.replaceChildren(createIcon(paths, "action-icon"));
    setActionLabel(button, label);
  };
  button.addEventListener("click", () => {
    const textElement = row.body.querySelector('.message-text');
    const copied = copyToClipboard(row.message.text);
    // The HTTP clipboard fallback uses a temporary textarea. Restore the
    // message as the keyboard location before making any manual selection.
    textElement.closest('article').focus({preventScroll: true});
    if (copied) {
      show("Copied", ACTION_ICON_PATHS.copied);
    } else {
      // Leave the text selected so the platform's copy shortcut still works.
      textElement.showSourceForSelection?.(row.message.text);
      getSelection().selectAllChildren(textElement);
      show("Text selected; press your copy shortcut", ACTION_ICON_PATHS.copy);
    }
    setRecallResult(button.getAttribute('aria-label'));
    renderRecallToolbar();
    clearTimeout(button.dataset.timer);
    button.dataset.timer = setTimeout(() => show("Copy", ACTION_ICON_PATHS.copy), 1600);
  });
  return button;
}

// Ferry serves plain HTTP, where navigator.clipboard does not exist at all:
// browsers expose it only to secure contexts. A synchronous execCommand inside
// the click is the one path that works in both contexts, and unlike the async
// API it cannot be deferred until the window is frontmost -- the click already
// proves that it is.
function copyToClipboard(text) {
  const holder = document.createElement("textarea");
  holder.value = text;
  holder.setAttribute("readonly", "");
  holder.style.position = "fixed";
  holder.style.top = "-1000px";
  document.body.append(holder);
  holder.select();
  try {
    return document.execCommand("copy");
  } catch {
    return false;
  } finally {
    holder.remove();
  }
}

async function readError(response) {
  return (await responseError(response)).message;
}

async function responseError(response) {
  try {
    const body = await response.json();
    const error = new Error(body.error?.message || `Request failed (${response.status})`);
    error.code = body.error?.code || "";
    return error;
  } catch {
    return new Error(`Request failed (${response.status})`);
  }
}

// Saving a fetched blob: URL fails in Android in-app WebViews, which hand the
// blob: URL to the system and find no app for it. The Server instead issues a
// short-lived link that needs no Bearer header, and the browser navigates to
// it, so its own downloader (or the system browser it hands off to) saves it.
async function downloadMessageFile(message, trigger) {
  const generation = authGeneration, visit = confirmationVisit;
  const current = () => generation === authGeneration && visit === confirmationVisit && !retracted.has(message.id) &&
    trigger.isConnected && !trigger.closest('[hidden]');
  if (!current()) return;
  const result = trigger?.closest('.message-result');
  result?.querySelector('.download-error')?.remove();
  activityStatus = "Downloading…";
  sendError = "";
  renderStatus();
  try {
    const response = await authenticatedFetch(`${messageFilePath(message)}/link`, { method: "POST", cache: "no-store", signal: authController.signal });
    if (!current()) return;
    if (response.status === 401) {
      showAccess("This device is no longer connected.");
      return;
    }
    if (!response.ok) throw new Error(await readError(response));
    const link = await response.json();
    if (!current()) return;
    const download = document.createElement("a");
    download.href = link.url;
    download.download = message.file.name;
    document.body.append(download);
    download.click();
    download.remove();
  } catch (error) {
    if (!current() || error.name === "AbortError") return;
    if (result) {
      const note = document.createElement('small');
      note.className = 'download-error'; note.setAttribute('role', 'status');
      note.textContent = `Could not download: ${error.message}`;
      result.append(note);
    } else sendError = error.message;
  } finally {
    if (generation === authGeneration) {
      activityStatus = "";
      renderStatus();
    }
  }
}

function loadMessages() { return pager.poll(); }

function confirmFeed(payload) {
  supportsEdit = Number.isSafeInteger(payload.next_edit_cursor) && payload.next_edit_cursor >= 0;
  messagesElement.classList.toggle('supports-edit', supportsEdit);
  if (editor) refreshEditor();
  welcomeGuide.hidden = false;
  connectionElement.textContent = 'Local'; connectionError = ''; renderStatus();
}

function applyHistory(page, initial) {
  timelineEdits.commit(page); // Recheck at synchronous admission, before changing any cursor.
  messageTags.seedHistory(page, initial);
  favorites.seedHistory(page, initial);
  // fileBatchLayout inserts by creation sequence (including the earliest member
  // of a group). Reuse the original rows, selections, and pending edit/recall guards.
  for (let i = page.messages.length - 1; i >= 0; --i) renderMessage(page.messages[i]);
  senderRuns.refresh(); // Settle run spacing before the pager restores the reading position.
  historyError = '';
  if (initial) {
    confirmFeed(page);
    initialNeedsBottom = !!page.messages.length;
  }
}

// Use the same small end zone for following new messages and offering the arrow.
function nearChatBottom(tolerance = 48) {
  return document.documentElement.scrollHeight - window.innerHeight - window.scrollY <= tolerance;
}

function updateJumpToBottom() {
  jumpToBottom.hidden = !chatVisible() || !rendered.size || nearChatBottom();
}

function applyFeed(page, limit, more) {
  const follow = chatVisible() && !imageGallery && !selectingMessages && !editor &&
    !document.activeElement?.closest('article.message, .file-batch, #history-paging') &&
    nearChatBottom();
  const restore = !follow && chatVisible() && (page.edited_messages || []).some(m =>
    rendered.has(m.id) && (m.reply_markup || rendered.get(m.id).message.reply_markup)) ? resultAnchor(messagesElement) : null;
  timelineEdits.commit(page);
  for (const id of page.retracted_ids || []) removeMessage(id);
  for (const message of page.edited_messages || []) receiveEdit(message, page.next_cursor);
  for (const message of page.messages) renderMessage(message);
  senderRuns.refresh(); // Settle run spacing before following the bottom.
  if (pager.liveOnly) notifications.openFeed(page.messages);
  timelineEdits.advanced(page.next_cursor);
  timelineFilter.feedChanged(page);
  const moreStars = favorites.readPage(page, limit, more);
  const moreTags = messageTags.readPage(page, limit);
  confirmFeed(page);
  if (restore) { restore(); historyMotion.sync(); }
  if (follow && page.messages.length) window.scrollTo({top: document.body.scrollHeight, behavior: page.messages.length === 1 ? 'smooth' : 'instant'});
  return moreStars || moreTags;
}

function updateHistoryControls() {
  const legacy = pager.paused, hasPages = legacy || !!pager.before;
  syncFilterDisabled();
  historyPaging.hidden = messagesElement.hidden || !hasPages;
  historyMore.setAttribute('aria-disabled', String(pager.busy));
  historyMore.setAttribute('aria-busy', String(pager.busy));
  const label = legacy ? 'Load next page' : 'Load older messages';
  if (historyMore.textContent !== label) historyMore.textContent = label;
  const isolated = Number(messagesElement.firstElementChild?.dataset.sequence) < pager.before;
  const note = historyError || (legacy ?
    'Older server: reading oldest first. Live updates resume when caught up.' :
    isolated ? 'Some messages between the opened result and recent history are not loaded.' : '');
  if (historyStatus.textContent !== note) historyStatus.textContent = note;
  welcome.hidden = messagesElement.hidden || rendered.size !== 0 || hasPages;
  if (initialNeedsBottom && chatVisible()) {
    initialNeedsBottom = false;
    window.scrollTo({top: document.body.scrollHeight, behavior: 'instant'});
  }
  historyMotion.sync();
}

function captureTimelineAnchor() {
  const top = recallToolbar.hidden ? 0 : Math.max(0, recallToolbar.getBoundingClientRect().bottom);
  const anchor = historyAnchor(messagesElement.querySelectorAll('article.message, .file-batch > summary'), top,
    delta => window.scrollBy({top: delta, behavior: 'instant'}));
  const focusedButton = document.activeElement === historyMore;
  return () => {
    if (!anchor || !chatVisible()) return;
    anchor.restore();
    if (focusedButton && historyPaging.hidden) anchor.node.focus({preventScroll: true});
    historyMotion.sync(); // The compensation isn't another up-scroll, even if the document shrank.
  };
}

function loadHistoryPage() {
  if (!chatVisible() || pager.busy || (!pager.paused && !pager.before)) return;
  void pager.more(); // Keep the previous status/geometry until the read actually commits.
}
historyMore.addEventListener('click', loadHistoryPage);

const scrollsChat = target => !target.closest('.composer-shell, .message-editor');
conversationElement.addEventListener('wheel', e => {
  if (e.ctrlKey || !scrollsChat(e.target)) return;
  const unit = e.deltaMode === 2 ? window.innerHeight : e.deltaMode === 1 ? 16 : 1;
  historyMotion.upward(-e.deltaY * unit);
}, {passive: true});
conversationElement.addEventListener('touchstart', e => { touchY = e.touches[0]?.clientY; }, {passive: true});
conversationElement.addEventListener('touchmove', e => {
  const y = e.touches[0]?.clientY;
  if (e.touches.length === 1 && touchY != null && scrollsChat(e.target)) historyMotion.upward(y - touchY);
  touchY = y;
}, {passive: true});
window.addEventListener('keydown', e => {
  if (e.defaultPrevented || (e.target !== document.body && !e.target.closest?.('#conversation')) ||
      e.target.closest?.('input, textarea, select, dialog, [contenteditable="true"]')) return;
  if (e.key === 'Home') historyMotion.upward(Infinity);
  else if (e.key === 'PageUp' || (e.key === ' ' && e.shiftKey && e.target === document.body)) historyMotion.upward(window.innerHeight);
  else if (e.key === 'ArrowUp') historyMotion.upward(40);
});
window.addEventListener('scroll', () => { historyMotion.scrolled(); updateJumpToBottom(); }, {passive: true});
window.addEventListener('resize', updateJumpToBottom);
const chatLayout = new ResizeObserver(entries => {
  // Keep the last message above even a multiline draft or attachment preview.
  for (const entry of entries) if (entry.target === composerShell && !composerShell.hidden) {
    const root = document.documentElement, oldHeight = root.scrollHeight;
    const atEnd = nearChatBottom(1);
    conversationElement.style.setProperty('--composer-clearance', `${composerShell.offsetHeight + 8}px`);
    if (atEnd && root.scrollHeight > oldHeight) window.scrollTo({top: root.scrollHeight, behavior: 'instant'});
  }
  updateJumpToBottom();
});
chatLayout.observe(messagesElement);
chatLayout.observe(composerShell);
jumpToBottom.addEventListener('click', () => {
  if (jumpToBottom.hidden || composerShell.hidden || conversationElement.hidden) return;
  // Move keyboard navigation to the composer without opening a touch keyboard.
  composer.focus({preventScroll: true});
  window.scrollTo({top: document.documentElement.scrollHeight, behavior: 'instant'});
  updateJumpToBottom();
});
// Keyboard focus and accessibility jumps can scroll as part of their default
// action. Re-baseline after that action, before handling the queued scroll event.
conversationElement.addEventListener('focusin', () => queueMicrotask(historyMotion.sync));

// Resolves to the stored message (or {} if its body is unreadable), false for a stale session.
async function sendText(text, expiresIn = 0, replyTo = '', replyGroup = false) {
  const generation = authGeneration;
  const response = await authenticatedFetch("/api/v1/messages/text", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({text, ...(expiresIn ? {expires_in: expiresIn} : {}), ...(replyTo ? {reply_to: replyTo} : {}), ...(replyTo && replyGroup ? {reply_to_group: true} : {})}),
    signal: authController.signal,
  });
  if (generation !== authGeneration) return false;
  if (response.status === 401) showAccess("This device is no longer connected.");
  if (!response.ok) throw new Error(await readError(response));
  return sentMessage(response);
}

// The status is the receipt. The body only shows whether the server applied the expiry.
async function sentMessage(response) {
  try { return await response.json() || {}; } catch { return {}; }
}

// fetch cannot report upload progress on a plain HTTP LAN address; XMLHttpRequest can.
// It answers like fetch: a Response, a TypeError when the network fails, the signal's reason when aborted.
function progressTransport(onProgress) {
  return (href, {method, headers, body, signal}) => new Promise((resolve, reject) => {
    const aborted = () => signal?.reason || new DOMException('The upload was cancelled.', 'AbortError');
    if (signal?.aborted) { reject(aborted()); return; }
    const xhr = new XMLHttpRequest(), abort = () => xhr.abort();
    const settle = () => signal?.removeEventListener('abort', abort);
    xhr.open(method, href); xhr.responseType = 'text';
    headers.forEach((value, name) => xhr.setRequestHeader(name, value));
    xhr.upload.addEventListener('progress', event => { if (event.lengthComputable && event.total) onProgress(event.loaded / event.total); });
    xhr.addEventListener('load', () => {
      settle();
      // As with redirect: "error", an answer from another address is not Ferry's.
      if (xhr.responseURL !== href || xhr.status < 200 || xhr.status > 599) { reject(new TypeError('Failed to fetch')); return; }
      const reply = new Headers();
      for (const line of xhr.getAllResponseHeaders().trim().split(/\r?\n/)) {
        const at = line.indexOf(':');
        if (at > 0) try { reply.append(line.slice(0, at).trim(), line.slice(at + 1).trim()); } catch { /* Not a header fetch would expose. */ }
      }
      resolve(new Response([204, 205, 304].includes(xhr.status) ? null : xhr.responseText, {status: xhr.status, headers: reply}));
    });
    xhr.addEventListener('error', () => { settle(); reject(new TypeError('Failed to fetch')); });
    xhr.addEventListener('abort', () => { settle(); reject(aborted()); });
    signal?.addEventListener('abort', abort, {once: true});
    xhr.send(body);
  });
}

function uploadFile(file, batchID, signal, expiresIn = 0, onProgress = null) {
  const form = new FormData();
  form.append("file", file, file.name);
  const headers = batchID ? {'X-Ferry-Batch-ID':batchID} : {};
  if (expiresIn) headers['X-Ferry-Expires-In'] = String(expiresIn);
  return authenticatedFetch('/api/v1/messages/file', {method:'POST', body:form, headers, signal, ...(onProgress ? {transport: progressTransport(onProgress)} : {})});
}

async function uploadMediaFile(file, batch, identity) {
  // Include the response body in the deadline; the short JSON receipt timeout
  // would prematurely abandon a legitimate multi-MiB file on a slow LAN.
  const controller = new AbortController(), abort = () => controller.abort();
  identity.throwIfAborted(); identity.addEventListener('abort', abort, {once:true});
  const timer = setTimeout(abort, 5 * 60 * 1000), {signal} = controller;
  try {
    const response = await uploadFile(file, batch, signal);
    signal.throwIfAborted();
    if (response.status === 401) { showAccess('This device is no longer connected.'); identity.throwIfAborted(); }
    if (response.status !== 201) {
      const error = await responseError(response); signal.throwIfAborted();
      // Only known pre-commit Ferry upload rejections release this file for
      // another explicit attempt. A proxy's own JSON error is not a receipt.
      error.rejected = (response.status === 400 && error.code === 'invalid_request') ||
        (response.status === 413 && error.code === 'payload_too_large');
      throw error;
    }
    const ack = await response.json(); signal.throwIfAborted();
    if (typeof ack?.id !== 'string' || !/^[a-f0-9]{32}$/.test(ack.id) || ack.kind !== 'file' || ack.agent ||
      ack.is_current_device !== true || (batch ? typeof ack.batch_id !== 'string' || !/^[a-f0-9]{32}$/.test(ack.batch_id) : ack.batch_id !== undefined) ||
      ack.file?.size !== file.size || ack.file.download_url !== `/api/v1/files/${ack.id}`) throw new Error('Invalid file upload receipt.');
    return ack;
  } finally { clearTimeout(timer); identity.removeEventListener('abort', abort); }
}

async function sendFile(file, batchID, expiresIn = 0, signal = authController.signal, onProgress = null) {
  const sizeError = fileSizeError(file);
  if (sizeError) throw new Error(sizeError);
  const generation = authGeneration;
  const response = await uploadFile(file, batchID, signal, expiresIn, onProgress);
  if (generation !== authGeneration) return false;
  if (response.status === 401) showAccess("This device is no longer connected.");
  if (!response.ok) throw new Error(await readError(response));
  return sentMessage(response);
}

async function loadSession() {
  if (!localGate.open || sessionLoading === authGeneration) return;
  if (!deviceToken) {
    await beginAccess();
    return;
  }
  const generation = authGeneration;
  const token = deviceToken;
  sessionLoading = generation;
  try {
    const response = await authenticatedFetch("/api/v1/session", { cache: "no-store", signal: authController.signal });
    if (generation !== authGeneration || token !== deviceToken) return;
    if (response.status === 401) {
      await beginAccess();
      return;
    }
    if (!response.ok) throw new Error(await readError(response));
    const payload = await response.json();
    if (generation !== authGeneration || token !== deviceToken || !localGate.open) return;
    await showApp(payload.device, response.headers);
  } catch (error) {
    if (generation !== authGeneration || token !== deviceToken || error.name === "AbortError") return;
    showAccess(error.message, false);
    connectionElement.textContent = "Offline";
  } finally {
    if (sessionLoading === generation) sessionLoading = null;
  }
}

async function beginAccess() {
  if (!localGate.open) return;
  const signal = authController.signal;
  try {
    const response = await fetch("/api/v1/access", { cache: "no-store", signal });
    if (!response.ok) throw new Error(await readError(response));
    const payload = await response.json();
    signal.throwIfAborted();
    if (payload.password_required) {
      showAccess("", true, true);
    } else {
      try {
        await joinAccess("");
      } catch (error) {
        // The setting can change after the public status read. Never leave a
        // credential-less browser at a dead end with its password field hidden.
        if (!signal.aborted) showJoinFailure(error);
      }
    }
  } catch (error) {
    if (!signal.aborted) {
      showAccess(error.message, false);
      connectionElement.textContent = "Offline";
    }
  }
}

function showJoinFailure(error) {
  const passwordRequired = error.code === "invalid_password";
  const keepPasswordField = passwordRequired || !passwordField.hidden;
  showAccess(error.message, true, keepPasswordField);
  if (!passwordRequired) connectionElement.textContent = "Offline";
}

async function joinAccess(password) {
  if (!localGate.open) return;
  const signal = authController.signal;
  if (!storageWritable()) throw new Error("Browser storage is unavailable. Enable site storage before connecting this device.");
  const response = await fetch("/api/v1/access/join", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Ferry-Device-Kind": localDeviceKind },
    body: JSON.stringify({ device_name: deviceNameInput.value, password }), signal,
  });
  if (!response.ok) throw await responseError(response);
  const payload = await response.json();
  signal.throwIfAborted();
  accessPasswordInput.value = "";
  deviceToken = payload.token;
  storageError = storeToken(payload.token) ? "" : "Browser storage is unavailable. Keep this tab open until you reconnect.";
  await showApp(payload.device, response.headers);
}

function pollServer() {
  if (!localGate.open) return;
  notifications.tick();
  if (currentDevice) {
    void sidebarUI.sync();
    if (!document.hidden || notifications.followsOpen) loadMessages();
    void timelines.refresh();
    if (!localAI.ordinary || activeView === 'settings') void localAI.refresh();
    agentProgress.sync();
  } else if (deviceToken) {
    loadSession();
  }
}

accessForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!localGate.open) return;
  const signal = authController.signal;
  const submit = accessForm.querySelector("button[type=submit]");
  submit.disabled = true;
  accessError.textContent = "";
  try {
    await joinAccess(accessPasswordInput.value);
  } catch (error) {
    if (!signal.aborted) showJoinFailure(error);
  } finally {
    submit.disabled = false;
  }
});

// The listed devices' meta lines and their last-seen ages, kept to tick between lists.
let deviceListing = null, devicesTimer = 0, devicesRefreshError = false;
function renderDeviceTimes() {
  if (!deviceListing) return;
  const elapsed = performance.now() - deviceListing.received;
  for (const {meta, device, age} of deviceListing.rows) {
    const presence = FerryPresence.presenceText(age, elapsed);
    meta.textContent = device.id === currentDevice?.id ? "This device" :
      `Connected ${new Date(device.created_at).toLocaleDateString()}${presence ? ` · ${presence}` : ''}`;
  }
}

async function loadDevices() {
  const generation = authGeneration;
  const response = await authenticatedFetch("/api/v1/devices", { cache: "no-store", signal: authController.signal });
  if (generation !== authGeneration) return;
  if (response.status === 401) {
    showAccess("This device is no longer connected.");
    return;
  }
  if (!response.ok) throw new Error(await readError(response));
  const payload = await response.json();
  if (generation !== authGeneration) return;
  const received = performance.now(), serverTime = Date.parse(payload.server_time);
  const ids = payload.devices.map(device => `${device.id}:${device.display_name || ''}`).join(); // A renamed person redraws.
  const ages = payload.devices.map(device => FerryPresence.ageAt(device, serverTime));
  // The same devices: update their times in place, so a focused Revoke button keeps focus.
  if (deviceListing?.ids === ids && deviceListing.rows.every(row => row.meta.isConnected)) {
    deviceListing.rows.forEach((row, i) => { row.age = ages[i]; });
    deviceListing.received = received;
    renderDeviceTimes();
    return;
  }
  deviceListing = {ids, received, rows: []};
  deviceList.replaceChildren();
  for (const [index, device] of payload.devices.entries()) {
    const row = document.createElement("div");
    row.className = "device-row";
    const copy = document.createElement("div");
    const name = document.createElement("div");
    name.className = "device-name";
    // The shared profile name, when set, leads; the device name still identifies the connection.
    if (device.display_name) {
      const person = document.createElement("span");
      person.className = "device-display-name";
      person.textContent = device.display_name;
      const connection = document.createElement("span");
      connection.className = "device-connection-name";
      connection.textContent = device.name;
      name.append(person, " ", connection);
    } else name.textContent = device.name;
    const meta = document.createElement("div");
    meta.className = "device-meta";
    deviceListing.rows.push({meta, device, age: ages[index]});
    copy.append(name, meta);
    const identity = document.createElement("div");
    identity.className = "device-identity";
    const icon = document.createElement("div");
    icon.className = "device-list-icon";
    icon.append(createDeviceIcon(device.kind));
    identity.append(icon, copy);
    row.append(identity);
    if (device.id !== currentDevice.id) {
      const revoke = document.createElement("button");
      revoke.className = "revoke";
      revoke.type = "button";
      revoke.textContent = "Revoke";
      revoke.addEventListener("click", async () => {
        const generation = authGeneration;
        // The row may be redrawn, or the session lost, while the question is open.
        const eligible = () => generation === authGeneration && revoke.isConnected && !revoke.disabled && !devicesPage.hidden;
        if (!eligible() || await requestConfirmation({title: `Revoke “${device.name}”?`,
          message: 'It will be disconnected from this server and must join again to use Ferry. API and AI tokens it issued will stop working.',
          action: 'Revoke device', destructive: true, returnFocus: revoke}) !== true || !eligible()) return;
        revoke.disabled = true;
        try {
          const result = await authenticatedFetch(`/api/v1/devices/${device.id}`, { method: "DELETE", signal: authController.signal });
          if (generation !== authGeneration) return;
          if (result.status === 401) {
            showAccess("This device is no longer connected.");
            return;
          }
          if (!result.ok) throw new Error(await readError(result));
          await loadDevices();
        } catch (error) {
          if (generation !== authGeneration || error.name === "AbortError") return;
          document.querySelector('#devices-status').textContent = error.message;
          revoke.disabled = false;
        }
      });
      row.append(revoke);
    }
    deviceList.append(row);
  }
  renderDeviceTimes();
}

timelineButton.addEventListener("click", () => selectView("timeline"));

// The shortcuts leave with the chat, so focus moves into the view they opened.
favoritesButton.addEventListener("click", () => {
  selectView("favorites");
  if (!favoritesPage.hidden && [favoritesButton, document.body].includes(document.activeElement)) {
    document.querySelector("#favorites-title").focus({preventScroll: true});
  }
});
searchButton.addEventListener("click", () => {
  selectView("search");
  document.querySelector("#search-query").focus();
});
// Back to timeline restores the reading position (like Timeline) and focuses the shortcut that opened the view.
for (const back of document.querySelectorAll(".back-to-chat")) back.addEventListener("click", () => {
  selectView("timeline");
  const opener = document.getElementById(back.dataset.opener);
  if (opener && !opener.closest("[hidden]")) opener.focus({preventScroll: true});
});
exportButton.addEventListener("click", () => selectView("export"));
function openTagsPage() {
  selectView("tags");
  if (!tagsPage.hidden) document.querySelector("#tags-title").focus({preventScroll: true});
}
tagsButton.addEventListener("click", openTagsPage);
window.addEventListener("storage", event => {
  if (localGate.open && (event.key === null || event.key === "ferry_device_token") && deviceToken && readStoredToken() !== deviceToken) {
    showAccess("The saved connection changed in another tab. Reload to use the current connection.");
  }
});

deviceButton.addEventListener("click", openDevices);
welcomeConnectButton.addEventListener("click", openDevices);

async function openDevices() {
  selectView("devices");
  const status = document.querySelector('#devices-status');
  const signal = authController.signal;
  status.textContent = ''; devicesRefreshError = false;
  watchDevices();
  try { await loadDevices(); } catch (error) { if (!signal.aborted) status.textContent = error.message; }
}

// While Devices is shown: tick the last-seen times every second and read the list again every ten,
// so a device in use doesn't look idle. Leaving the page, hiding the tab or locking stops it.
function watchDevices() {
  clearInterval(devicesTimer);
  let ticks = 0, reading = false;
  devicesTimer = setInterval(async () => {
    if (devicesPage.hidden || !localGate.open || !currentDevice) { clearInterval(devicesTimer); return; }
    renderDeviceTimes();
    if (++ticks % 10 || document.hidden || reading) return;
    const status = document.querySelector('#devices-status'), signal = authController.signal;
    reading = true;
    try {
      await loadDevices();
      if (devicesRefreshError) { devicesRefreshError = false; status.textContent = ''; }
    } catch (error) {
      if (!signal.aborted) { devicesRefreshError = true; status.textContent = `Could not refresh the device list: ${error.message}`; }
    } finally { reading = false; }
  }, 1000);
}

settingsButton.addEventListener('click', event => {
  selectView('settings');
  // Bring keyboard users to the heading without moving a pointer user's reading position.
  if (!settingsPage.hidden) document.getElementById('settings-title').focus({preventScroll: event.detail !== 0});
});
// These links move the reading position only. Native fragment navigation would add a Back entry.
for (const link of settingsPage.querySelectorAll('.settings-index a')) link.addEventListener('click', event => {
  if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.altKey || event.shiftKey) return;
  event.preventDefault();
  const heading = document.getElementById(link.hash.slice(1));
  heading.focus({preventScroll: true});
  heading.scrollIntoView({block: 'start'});
});
document.querySelector('#profile-button').addEventListener('click', () => {
  if (!localGate.open || !currentDevice) return;
  // Re-entering Settings would clear password drafts and re-read shared policy.
  if (settingsPage.hidden) selectView('settings');
  if (settingsPage.hidden) return; // Checking the local lock can close the shell.
  integrations.close();
  document.querySelector('#profile-title').focus();
  document.querySelector('#local-profile').scrollIntoView({block: 'nearest'});
});

function createSharedAccessSettings() {
  const form = document.querySelector('#shared-access-settings');
  const field = form.querySelector('#settings-password'), save = form.querySelector('#save-access');
  const remove = form.querySelector('#remove-access');
  const retry = form.querySelector('#retry-access'), status = form.querySelector('output');
  let required = null, visit = null, pendingWrite = null;
  const active = () => localGate.open && currentDevice && !settingsPage.hidden && !document.hidden;
  function updateSave() { save.disabled = required === null || !field.value; }
  function render(state, message, failed = false) {
    required = state;
    remove.hidden = state !== true;
    field.placeholder = state === true ? '********' : '';
    field.disabled = state === null;
    save.textContent = state === null ? 'Save new password' : state ? 'Change shared password' : 'Set shared password';
    updateSave();
    status.textContent = message;
    retry.hidden = !failed;
  }
  function clear() {
    visit?.abort();
    visit = null;
    field.value = '';
    render(null, '');
  }
  async function request(view, options, expected) {
    const current = () => !view.aborted && !options.signal.aborted && active();
    // Never display response text (it might reflect the submitted password).
    const failed = detail => render(null, `Could not confirm the shared password setting. ${detail}`, true);
    try {
      const response = await authenticatedFetch('/api/v1/settings/access', {cache: 'no-store', ...options});
      if (!current()) return;
      if (response.status === 401) { showAccess('This device is no longer connected.'); return; }
      if (!response.ok) return failed(`Server returned HTTP ${response.status}.`);
      const {password_required: confirmed} = await response.json();
      if (!current()) return;
      if (typeof confirmed !== 'boolean' || (expected !== undefined && confirmed !== expected)) return failed('Unexpected server response.');
      render(confirmed, confirmed ? 'Password enabled for new devices.' : 'No password is required for new devices.');
    } catch {
      // A failed PUT may have reached the server. Retry reads status; it never replays a write.
      if (current()) failed('Check the connection and retry.');
    }
  }
  async function load() {
    clear();
    if (!active()) return;
    const view = (visit = new AbortController()).signal;
    render(null, 'Checking shared password…');
    // Leaving Settings cancels a read, not a submitted change. On return, read *after* that change settles.
    if (pendingWrite) await pendingWrite;
    if (!view.aborted && active()) await request(view, {signal: view});
  }
  async function change(removing) {
    if (!active() || pendingWrite || required === null || document.querySelector('dialog[open]')) return;
    if (removing) {
      const owner = visit, scope = confirmationScope(remove), draft = field.value;
      const eligible = () => owner && owner === visit && !owner.signal.aborted && scope && confirmationScope(remove) === scope &&
        required === true && !pendingWrite && !remove.disabled && remove.form === form && field.form === form && field.value === draft;
      if (!eligible() || await requestConfirmation({title: 'Remove shared access password?',
        message: 'New devices will be able to join without a password. This does not change the local app lock.',
        action: 'Remove password', destructive: true}) !== true || !eligible()) return;
    } else if (!field.value) return;
    const body = JSON.stringify({password: removing ? '' : field.value});
    clear();
    const view = (visit = new AbortController()).signal;
    render(null, removing ? 'Removing shared password…' : 'Saving shared password…');
    const write = pendingWrite = request(view, {method: 'PUT', headers: {'Content-Type': 'application/json'}, body, signal: authController.signal}, !removing);
    await write;
    if (pendingWrite === write) pendingWrite = null;
  }
  field.addEventListener('input', updateSave);
  form.addEventListener('submit', event => { event.preventDefault(); void change(false); });
  remove.addEventListener('click', () => void change(true));
  retry.addEventListener('click', load);
  document.addEventListener('visibilitychange', () => { if (!settingsPage.hidden) void load(); });
  return {load, clear, disconnect() { clear(); pendingWrite = null; }};
}

// The address another device should open is the one this browser is using.
// location.origin carries no path, query or fragment, and the device token
// lives in localStorage, so neither the token nor a password can leak into it.
function renderConnectSection() {
  const address = location.origin;
  serverAddressInput.value = address;
  connectQR.replaceChildren();
  connectQR.hidden = true;
  if (isLocalOnlyHost(location.hostname)) {
    connectHint.textContent = "This page is open at an address only this computer can reach. Open Ferry through the server's LAN IP, such as http://192.168.1.20:42817, then connect other devices from there.";
    return;
  }
  try {
    connectQR.append(qrCodeSVG(address));
    connectQR.hidden = false;
    connectHint.textContent = "";
  } catch {
    connectQR.replaceChildren();
    connectHint.textContent = "The QR code could not be created. Type or copy the address on the other device instead.";
  }
}

function isLocalOnlyHost(hostname) {
  const host = hostname.replace(/^\[|\]$/g, "").toLowerCase();
  return host === "localhost" || host.endsWith(".localhost") || /^127\./.test(host) || /^0\.0\.0\.0$/.test(host) ||
    host === "::1" || host === "::" || host.startsWith("::ffff:7f") || host.startsWith("::ffff:127.");
}

function qrCodeSVG(text) {
  const code = qrcodegen.QrCode.encodeText(text, qrcodegen.QrCode.Ecc.MEDIUM);
  const border = 4;
  const size = code.size + border * 2;
  const namespace = "http://www.w3.org/2000/svg";
  const svg = document.createElementNS(namespace, "svg");
  svg.setAttribute("viewBox", `0 0 ${size} ${size}`);
  svg.setAttribute("role", "img");
  svg.setAttribute("aria-label", `QR code for ${text}`);
  svg.setAttribute("shape-rendering", "crispEdges");
  const ground = document.createElementNS(namespace, "rect");
  ground.setAttribute("width", String(size));
  ground.setAttribute("height", String(size));
  ground.setAttribute("fill", "#ffffff");
  let modules = "";
  for (let y = 0; y < code.size; y += 1) {
    for (let x = 0; x < code.size; x += 1) {
      if (code.getModule(x, y)) modules += `M${x + border},${y + border}h1v1h-1z`;
    }
  }
  const path = document.createElementNS(namespace, "path");
  path.setAttribute("d", modules);
  path.setAttribute("fill", "#000000");
  svg.append(ground, path);
  return svg;
}

copyAddressButton.addEventListener("click", () => {
  const copied = copyToClipboard(serverAddressInput.value);
  connectStatus.textContent = copied ? "Address copied." : "Copy failed. Select the address and copy it yourself.";
  connectStatus.classList.toggle("error", !copied);
  if (!copied) {
    serverAddressInput.focus();
    serverAddressInput.select();
  }
});
serverAddressInput.addEventListener("focus", () => serverAddressInput.select());

composer.addEventListener("submit", async (event) => {
  event.preventDefault();
  const total = attachmentQueue.childElementCount;
  const text = textInput.value;
  if (!currentDevice || !timelines.ready || activeView !== 'timeline' || !chatVisible() || !localGate.open || sendProgress ||
    voice.busy || document.querySelector('dialog[open]') || (!total && !text.trim())) return;
  if (!localAI.ordinary) {
    notifications.agentTurn(localAI.capability);
    if (total) { setAttachmentMenuOpen(false); await interactions.sendMedia(); }
    else await interactions.sendDraft();
    return;
  }
  const generation = authGeneration, expiry = expiryComposer.seconds;
  let expiryIgnored = false;
  // Cancel aborts only this Send's upload; losing the session aborts it too.
  const cancel = new AbortController(), identity = authController.signal, relay = () => cancel.abort();
  identity.addEventListener('abort', relay, {once: true});
  if (total) sendCancel = cancel;
  attachmentError = sendError = sendResult = "";
  sendProgress = "Sending…";
  setAttachmentMenuOpen(false);
  updateComposer();
  renderStatus();
  try {
    if (total) {
      // Lock this explicit Send to its original queue. Commit each ACK before
      // starting the next POST; failure leaves the head and its tail for retry.
      const fresh = Array.from(attachmentQueue.children).filter(chip => !queuedBatchIDs.has(chip));
      const batchID = fresh.length > 1 ? Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, '0')).join('') : '';
      for (const chip of fresh) { queuedBatchIDs.set(chip, batchID); queuedExpiry.set(chip, expiry); }
      const bytes = Array.from(attachmentQueue.children).reduce((sum, chip) => sum + (queuedFiles.get(chip)?.size || 0), 0);
      let sent = 0;
      for (let i = 0; i < total; i++) {
        const chip = attachmentQueue.firstElementChild;
        const file = queuedFiles.get(chip), expiresIn = queuedExpiry.get(chip);
        sendProgress = `Sending ${i + 1} of ${total}: ${file.name}…`;
        const upload = uploadState = {index: i, total, name: file.name, sent, loaded: 0, bytes};
        renderStatus();
        const ack = await sendFile(file, queuedBatchIDs.get(chip), expiresIn, cancel.signal, part => {
          if (uploadState !== upload) return; // A later file, or a Send that already ended.
          upload.loaded = part * file.size; renderUpload();
        });
        if (!ack || generation !== authGeneration) return;
        sent += file.size;
        chip.remove();
        // Never send the rest of the queue without the expiry the user chose.
        if (expiresIn && typeof ack.expires_at !== 'string') { expiryIgnored = true; break; }
      }
      if (total > 1 && !expiryIgnored) sendResult = `Sent ${total} files.`;
    } else {
      if (new Blob([text]).size > 65536) throw new Error('Text exceeds 64 KiB. Shorten the message or send a .txt file.');
      const reply = interactions.replyTarget();
      if (reply === false) return; // The preview explains; never send it as a plain message.
      const ack = await sendText(text, expiry, reply?.id, reply?.group);
      if (!ack || generation !== authGeneration) return;
      if (reply) interactions.replySent(reply.key);
      if (textInput.value === text) textInput.value = "";
      resizeComposer();
      expiryIgnored = expiry > 0 && typeof ack.expires_at !== 'string';
    }
    // Only a confirmed send of the text, or of the whole queue, returns the choice to the default.
    if (expiryIgnored) sendError = EXPIRY_IGNORED;
    else expiryComposer.sent();
  } catch (error) {
    if (generation !== authGeneration) return;
    if (total && cancel.signal.aborted) {
      // The user's Cancel: confirmed files stay sent, the rest stay queued for another Send.
      const remaining = attachmentQueue.childElementCount, file = queuedFiles.get(attachmentQueue.firstElementChild);
      sendResult = `Sending cancelled. Sent ${total - remaining} of ${total}; ${remaining} still queued.`;
      // Once the whole file has left, only the server knows whether it was stored.
      if (file && uploadState && uploadState.loaded >= file.size) sendResult += ` “${file.name}” may have arrived: check your timeline before sending it again.`;
    } else if (total) {
      const remaining = attachmentQueue.childElementCount;
      const file = queuedFiles.get(attachmentQueue.firstElementChild);
      attachmentError = `Sent ${total - remaining} of ${total}; ${remaining} still queued. Stopped on “${file.name}”: ${error.message}`;
      if (error instanceof TypeError) attachmentError += " Check your timeline before retrying.";
    } else {
      sendError = error.message;
    }
    return;
  } finally {
    identity.removeEventListener('abort', relay);
    const cancelFocused = document.activeElement === sendCancelButton;
    if (sendCancel === cancel) { sendCancel = null; uploadState = null; }
    if (generation === authGeneration) {
      sendProgress = "";
      updateComposer();
      renderStatus();
      if (cancelFocused) composer.focus({preventScroll: true}); // The bar and its Cancel are gone.
    } else renderUpload();
  }
  await loadMessages();
  if (generation === authGeneration && activeView === "timeline" && chatVisible() && !sendProgress) {
    window.scrollTo({ top: document.body.scrollHeight, behavior: "smooth" });
  }
});

textInput.addEventListener("input", () => {
  interactions.inputChanged();
  if (attachmentError || sendResult) setAttachmentError("");
  updateComposer();
  resizeComposer();
});

textInput.addEventListener("paste", async (event) => {
  if (event.defaultPrevented || !event.cancelable) return;
  const scope = confirmationScope(textInput);
  if (!scope || sendProgress) { event.preventDefault(); return; }
  const image = pastedImage(event);
  // A queued attachment disables text entry, not the existing image queue.
  if (!image && (textInput.disabled || textInput.readOnly)) { event.preventDefault(); return; }
  if (image) {
    event.preventDefault();
    stageAttachments([image]);
    return;
  }
  if (!preferences['offer-long-paste'] || interactions.quoteDraft) return;
  const text = event.clipboardData?.getData('text/plain');
  if (!text || new Blob([text]).size <= 65536) return;
  // ClipboardEvent owns the data only during dispatch. Suppress the default
  // now; never re-read the system clipboard or replay a paste/Send later.
  event.preventDefault();
  if (preferences['long-paste'] === 'ask') {
    const {value, selectionStart: start, selectionEnd: end, selectionDirection: direction} = textInput;
    const queue = await requestConfirmation({title: 'Queue pasted text as a file?',
      message: 'Search can find the .txt filename, not the text inside it. Nothing is sent until you choose Send.',
      action: 'Queue .txt file', cancelLabel: 'Keep as text', returnFocus: textInput,
      // Closing a modal can reset a textarea's selection to 0..0 on focus.
      // Validate the original range *before* the browser restores focus.
      isCurrent: () => textInput.selectionStart === start && textInput.selectionEnd === end});
    if ((queue !== false && queue !== true) || confirmationScope(textInput) !== scope || document.activeElement !== textInput ||
      textInput.disabled || textInput.readOnly || sendProgress ||
      attachmentQueue.childElementCount || !preferences['offer-long-paste'] || preferences['long-paste'] !== 'ask' || textInput.value !== value) return;
    textInput.setSelectionRange(start, end, direction);
    if (queue === false) {
      // Textareas normalize newlines; compute the caret in their native units.
      textInput.setRangeText(text.replace(/\r\n?/g, '\n'), start, end, 'end');
      textInput.dispatchEvent(new InputEvent('input', {bubbles: true, inputType: 'insertFromPaste', data: text}));
      return;
    }
  }
  const stamp = new Date().toISOString().replace(/[:.]/g, '-');
  stageAttachments([new File([text], `Pasted-${stamp}.txt`, {type: 'text/plain;charset=utf-8'})]);
});

textInput.addEventListener("keydown", (event) => {
  if (document.querySelector('dialog[open]') || interactions.keydown(event)) return;
  if (event.key === 'Enter' && !event.shiftKey && !event.altKey && !event.isComposing && event.keyCode !== 229 &&
      (preferences['enter-mode'] === 'enter' || event.ctrlKey || event.metaKey)) {
    event.preventDefault();
    if (!sendButton.disabled) composer.requestSubmit();
  }
});

// During dragover the data store is protected: files can be empty until drop.
function isFileDrag(transfer) {
  return transfer && (Array.from(transfer.types).includes("Files") || transfer.files.length > 0 ||
    Array.from(transfer.items || []).some(item => item.kind === "file"));
}

function targetsChat(event) {
  const path = event.composedPath();
  return chatVisible() && path.includes(conversationElement) && !path.includes(editor?.form);
}

// Suppress browser file navigation everywhere, but only accept files in chat.
// Non-file drags keep their native default, including dropping text into the field.
window.addEventListener("dragover", event => {
  if (!isFileDrag(event.dataTransfer)) return;
  event.preventDefault();
  event.dataTransfer.dropEffect = targetsChat(event) && !sendProgress ? "copy" : "none";
});
window.addEventListener("drop", event => {
  const transfer = event.dataTransfer;
  if (!isFileDrag(transfer)) return;
  event.preventDefault();
  if (!targetsChat(event) || sendProgress) return;

  const items = Array.from(transfer.items || []).filter(item => item.kind === "file");
  if (!transfer.files.length || items.length > transfer.files.length || items.some(item => item.webkitGetAsEntry?.()?.isDirectory)) {
    setAttachmentError("Drop files, not folders. Nothing was added.");
  } else {
    stageAttachments(transfer.files, { fromDrop: true });
  }
});

attachButton.addEventListener("click", () => setAttachmentMenuOpen(attachmentMenu.hidden));
choosePhotosButton.addEventListener("click", () => {
  setAttachmentMenuOpen(false);
  attachButton.focus();
  photoInput.click();
});
chooseFilesButton.addEventListener("click", () => {
  setAttachmentMenuOpen(false);
  attachButton.focus();
  fileInput.click();
});
for (const picker of [photoInput, fileInput]) {
  picker.addEventListener("change", () => {
    stageAttachments(picker.files);
    picker.value = "";
  });
}
document.addEventListener("click", (event) => {
  if (!attachmentMenu.hidden && !attachmentPicker.contains(event.target)) setAttachmentMenuOpen(false);
});
document.addEventListener("keydown", (event) => {
  if (event.key === "Escape" && !attachmentMenu.hidden) {
    setAttachmentMenuOpen(false);
    attachButton.focus();
  }
});
attachmentQueue.addEventListener("click", event => {
  const button = event.target.closest(".remove-file");
  if (!button || sendProgress || interactions.attachmentsLocked) return;
  const chip = button.closest(".file-chip");
  const next = chip.nextElementSibling || chip.previousElementSibling;
  chip.remove();
  setAttachmentError("");
  updateComposer();
  (next?.querySelector(".remove-file") || textInput).focus();
});
window.addEventListener("resize", resizeComposer);

updateComposer();
resizeComposer();
browserSettings.bind(id => {
  if (id === 'profile-photo' || id === 'profile-name') {
    if (currentDevice && localGate.open && (id === 'profile-photo' ? supportsSenderPhotos : supportsSenderNames)) {
      void senderRuns.share([id === 'profile-photo' ? 'photo' : 'name']);
    }
    return;
  }
  if (id === 'storage-enabled' || id === 'storage-style') { sidebarUI.appearance(); return; }
  if (id === 'play-bar') { FerryMedia.check(); return; }
  if (id === 'images' || id === 'group-files') imageGallery?.close();
  favorites.preferenceChanged(id);
  messageSearch.preferenceChanged(id);
  timelineFilter.preferenceChanged(id);
  if (id === 'group-files') { contextActions.close(); batches.refresh(); }
  else if (id === 'images' || id === 'links' || id === 'auto-youtube-thumbnails') {
    if (id === 'links') syncLinkPreviews();
    for (const {message, article} of rendered.values()) {
      const body = article.querySelector('.message-body');
      if (id === 'images' && message.kind === 'file') displayFile(body, message);
      if (id !== 'images' && message.kind === 'text') renderPreviewText(body, message);
    }
  }
});
let pollTimer;
const localGate = createLocalGate({
  onOpen() {
    browserSettings.reload();
    renderConnectSection();
    deviceToken = readStoredToken();
    void loadSession();
    pollTimer = window.setInterval(pollServer, 1500);
  },
  onClose() {
    window.clearInterval(pollTimer);
    showAccess(); // Abort requests, invalidate callbacks and discard the old session before re-entry.
    deviceList.replaceChildren();
    currentDeviceElement.textContent = '';
  },
});
const sidebarUI = createSidebar(sidebar, {preferences, request: authenticatedFetch, online: () => !connectionError,
  session: () => localGate.open && !sidebar.hidden && deviceToken && (storageError || deviceToken === readStoredToken()) ? currentDevice : null});
localGate.check();
