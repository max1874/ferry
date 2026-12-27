// The chat arrives after load and opens at its newest message; a restored offset would be for another height.
history.scrollRestoration = 'manual';
const messagesElement = document.querySelector("#messages");
const chatMenu = createMenuButton(document.querySelector('#chat-more'),document.querySelector('#chat-more-menu'));
const recallToolbar = document.querySelector("#recall-toolbar");
const selectMessagesButton = document.querySelector("#select-messages");
const cancelSelectionButton = document.querySelector("#cancel-selection");
const recallSelectedButton = document.querySelector("#recall-selected");
const selectionCount = document.querySelector("#selection-count");
const recallResult = document.querySelector("#recall-result");
const selectionFeedback = document.querySelector("#selection-feedback");
const sidebar = document.querySelector("#sidebar");
const welcome = document.querySelector("#welcome");
const conversationElement = document.querySelector("#conversation");
const composerShell = document.querySelector("#composer-shell");
const jumpToBottom = document.querySelector("#jump-to-bottom");
const composer = document.querySelector("#composer");
const textInput = document.querySelector("#text");
const photoInput = document.querySelector("#photo");
const fileInput = document.querySelector("#file");
const attachmentPicker = document.querySelector("#attachment-picker");
const attachButton = document.querySelector("#attach");
const attachmentMenu = document.querySelector("#attachment-menu");
const choosePhotosButton = document.querySelector("#choose-photos");
const chooseExpiryButton = document.querySelector("#choose-expiry");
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
const currentDeviceElement = document.querySelector("#current-device");
const deviceList = document.querySelector("#device-list");
const settingsButton = document.querySelector("#settings-button");
const settingsPage = document.querySelector("#settings-page");
const tagsButton = document.querySelector("#tags-button"), tagsPage = document.querySelector("#tags-page");
const devicesStatus = document.querySelector("#devices-status");
const welcomeGuide = document.querySelector("#welcome-guide");
const welcomeConnectButton = document.querySelector("#welcome-connect");
const welcomeText = document.querySelector("#welcome-guide p"), ordinaryWelcome = welcomeText.textContent;
const serverAddressInput = document.querySelector("#server-address");
const copyAddressButton = document.querySelector("#copy-address");
const connectStatus = document.querySelector("#connect-status");
const connectHint = document.querySelector("#connect-hint");
const connectQR = document.querySelector("#connect-qr");
// Before the other Escape handlers: the notice and the drawer close first.
const sidebarLayout = createSidebar();

const messageImages = new Map();
const queueImagePreview = createImagePreviewQueue();
const pendingImages = new WeakMap();
const imageRequests = new Map();
const coveredFigures = new Set();
const galleryFiles = new WeakMap(), suspendedFigures = new WeakMap();
// Loading every image the moment it renders would fetch a whole backlog at
// once; the margin still starts the fetch before the image is on screen.
const IMAGE_NEAR_VIEWPORT_PX = 400;
const imageObserver = new IntersectionObserver((entries) => {
  for (const entry of entries) {
    if (!entry.isIntersecting || !entry.target.isConnected || entry.target.closest('[hidden], details:not([open])')) continue;
    imageObserver.unobserve(entry.target);
    if (imageGallery || document.hidden) coveredFigures.add(entry.target);
    else loadMessageImage(entry.target);
  }
}, { rootMargin: `${IMAGE_NEAR_VIEWPORT_PX}px` });
const IMAGE_LOAD_TIMEOUT_MS = 60000;
// Image clipboard writes exist only in secure contexts (HTTPS or localhost),
// and PNG is the one image type every browser accepts.
const imageClipboard = window.isSecureContext && typeof window.ClipboardItem === "function" &&
  typeof navigator.clipboard?.write === "function" && ClipboardItem.supports?.("image/png") !== false;

let cursor = 0;
let retractionCursor = 0;
let editCursor = 0;
let supportsEdit = false;
let supportsPreviewDismissal = false;
let supportsTextHistory = false;
let supportsLocalAI = false;
let supportsMessageForward = false;
let supportsReplies = false, supportsReplyGroups = false;
let editor = null;
const retracted = new Set();
let supportsHistory = false;
let historyError = "", initialNeedsBottom = false, touchY = null;
const historyPaging = document.querySelector("#history-paging"), historyMore = document.querySelector("#history-more"), historyStatus = document.querySelector("#history-status");
let sessionLoading = null;
let devicesRead = null;
let devicesDue = 0;
let devicesTimer = null;
let deviceListing = null;
let currentDevice = null;
let deviceToken = readStoredToken();
let authGeneration = 0;
let authController = new AbortController();
const imagePreviewCache = createImagePreviewCache({
  request: authenticatedFetch,
  session: () => currentDevice && localGate.open && !document.hidden && authController.signal,
  // A failed validation retires the preview only: the feed, not the cache, decides whether a message was recalled.
  invalidated: ids => retirePreviews(ids),
  resident: () => [
    ...Array.from(messageImages.keys(), figure => pendingImages.get(figure)?.id),
    ...(imageGallery?.activeIDs || []),
    ...exportManager.activePreviewIDs,
  ].filter(Boolean),
  expired: ids => retirePreviews(ids),
  report: text => setAttachmentError(text),
});
// An invalidated figure then falls back to a file card in its load; an expired one reloads.
function retirePreviews(ids) {
  const retired = new Set(ids);
  for (const figure of Array.from(messageImages.keys())) {
    const message = pendingImages.get(figure), body = figure.closest('.message-body');
    if (message && body && retired.has(message.id)) displayFile(body,message);
  }
  if (imageGallery?.activeIDs.some(id => retired.has(id))) imageGallery.close();
  for (const id of ids) exportManager.invalidatePreview?.(id);
}

let activityStatus = "";
let connectionError = "";
let sendError = "";
let storageError = "";
let attachmentError = "";
// The ordered list owns its entries. Equal filenames (even the same File
// picked twice) are independent, and removing a chip releases that entry.
const queuedFiles = new WeakMap();
const voiceFiles = new WeakMap(); // Recorded file → its duration, which its own bytes may not state.
const queuedBatchIDs = new WeakMap();
const queuedImageResults = new WeakMap(); // A partial batch keeps only its confirmed downgrade IDs.
const queuedExpiry = new WeakMap(); // Freeze the expiry with each queued send, including its retry.
const EXPIRY_IGNORED = 'This Ferry server did not apply the expiry, so the last message was sent without one. Update the server to send expiring messages.';
const tilePreviews = new Map(); // Queued file's tile → what releases its preview.
// A file Send locks the composer to its queue; a text Send only disables Send,
// so the message field keeps focus and can take the next message.
let uploadState = null, sendCancel = null;
const sendProgressBox = document.querySelector('#send-progress'), sendProgressLabel = document.querySelector('#send-progress-label');
const sendCancelButton = document.querySelector('#send-cancel');
let sendProgress = "";
let sendingText = false;
let sendResult = "";
let imageSendNotice = "";
let activeView = "timeline";
let confirmationVisit = 0;
let selectingMessages = false;
let recallingSelection = false;
// Kept after a partial attempt so its remaining selection offers Retry.
let recallAttempt = null;
const rendered = new Map();
// Each result surface owns its row objects. Never resolve a result action
// through the hidden chat, even when that chat contains the same message ID.
const resultLists = new Map();
const pendingResultUpdates = new Set();
let timelineVirtualizer = null;
function logicalArticles(root) {
  if (timelineVirtualizer && (root === messagesElement || messagesElement.contains(root))) return timelineVirtualizer.articles(root);
  const mounted = [...root.querySelectorAll('article.message')];
  return timelineVirtualizer && root.contains(messagesElement) ?
    [...new Set([...mounted, ...timelineVirtualizer.articles()])] : mounted;
}
function logicalArticleLocation(article) {
  return timelineVirtualizer && rendered.get(article?.dataset.messageId)?.article === article ?
    timelineVirtualizer.location(article) : article;
}
// Live connector work in the managed timeline. Never a message: it only
// mirrors the connector's latest snapshot and decorates the reply it became.
const agentProgress = createAgentProgress({
  context: () => ({room: timelines.id, signal: authController.signal,
    active: !!currentDevice && localGate.open && timelines.ready && activeView === 'timeline' && chatVisible() && !document.hidden &&
      !!deviceToken && (!!storageError || readStoredToken() === deviceToken) && localAI.capability?.can_operate === true}),
  request: authenticatedFetch, lostSession: () => connectionLost(),
  list: document.querySelector('#agent-progress'), row: id => rendered.get(id),
  paintText(host, text) {
    // Live progress is not a stored message yet, so there is nothing to ask a card for: addresses only, never HTML.
    renderMessageLinks(host, {text}, {cards: false, videos: false});
  },
  atBottom: () => nearChatBottom(), changed: () => updateJumpToBottom(),
  toBottom: () => showNewest(),
  replyArrived: () => void loadMessages(),
});

const messageData = new Map();
// Keep profile values, not history bodies. Removed result articles remain collectible.
const senderProfiles = new Map(), messageFrames = new WeakMap();
const preferences = browserSettings.values;
let supportsProfiles = false;
const favoritesButton = document.querySelector('#chat-favorites');
const favoritesPage = document.querySelector('#favorites-page');
const integrations = createIntegrations({
  session: () => localGate.open && currentDevice && activeView === 'settings' && !settingsPage.hidden &&
    deviceToken && deviceToken === readStoredToken() && authController.signal,
  deviceId: () => currentDevice?.id,
  bridgeBinding: () => localAI.bridgeBinding, bridgeTimeline: () => localAI.bridgeTimeline,
  bridgeRevision: () => localAI.bridgeRevision,
  request: authenticatedFetch, lostSession: () => connectionLost(),
});
const messageTags = createTags({articles:logicalArticles, location:logicalArticleLocation, session: () => localGate.open && currentDevice && timelines.ready && authController.signal,
  request: authenticatedFetch, lostSession: () => connectionLost(),
  room: () => ({id: timelines.id, name: timelines.name || 'Default', rooms: timelines.rooms.map(room => ({id: room.id, name: room.name}))}),
  refreshRooms: () => void timelines.refresh(true), recalled: retracted, messagesElement, openPage: openTagsPage, changed: tagQueriesChanged, filterChanged: tagFilterChanged,
  busyChanged: () => renderRecallToolbar(),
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

const currentEdits = createTimelineEdits(editVersion, id => messageData.get(id), retracted);
const favorites = createFavorites({
  rows: rendered, recalled: retracted, messagesElement,
  session: () => localGate.open && currentDevice && authController.signal,
  actionScope: confirmationScope, put: putFavorite, reveal: openFavoriteMessage,
  actionRows: id => [...resultLists.values()].map(result => result.rows.get(id)),
  canAct: row => actionRowIsCurrent(row) && !selectingMessages,
  latest: id => messageData.get(id) || currentEdits.pending(id), searchRow: id => messageSearch.row(id),
  checkOriginals: currentEdits.commit, observeProfiles: followSenderProfiles,
  fetchPage: (before, signal) => readCurrentOriginals((supportsHistory ? '/api/v1/messages?history=favorites&limit=' : '/api/v1/favorites?limit=') + RESULT_PAGE_SIZE + (before ? '&before=' + before : ''), signal),
});
favoritesButton.addEventListener('click', () => { if (favorites.shown) selectView('favorites'); });
let imageGallery = null;
const batches = fileBatchLayout(messagesElement, () => preferences['group-files'], {selectable:true,
  articles:logicalArticles, location:logicalArticleLocation,
  withArticles: work => timelineVirtualizer ? timelineVirtualizer.mutate(work) : work(),
  articleAction: article => replyQuote.action(rendered.get(article.dataset.messageId)),
  groupAction: rows => supportsReplyGroups ? replyQuote.action(rows[0], rows.length) : null,
});
// Group layout inspects real articles. Reparent metadata synchronously without
// reacquiring offscreen thumbnail resources; the DOM window is restored before paint.
for (const name of ['add','removed','refresh','reveal','expandAll']) {
  const original = batches[name];
  batches[name] = (...args) => timelineVirtualizer ? timelineVirtualizer.mutate(() => original(...args)) : original(...args);
}
function replyContext() {
  return {room:timelines.id, ordinary:localAI.ordinary, cap:localAI.capability,
    hint:'Message the AI connector', status:localAI.chatStatus(attachmentQueue.childElementCount),
    replies:supportsReplies, visit:confirmationVisit,
    active:!!currentDevice && localGate.open && timelines.ready && activeView === 'timeline' && chatVisible() &&
      !!deviceToken && (!!storageError || readStoredToken() === deviceToken),
    blocked:!!(sendProgress || sendingText || editor || selectingMessages || voice.busy),
    files:attachmentQueue.childElementCount, signal:authController.signal};
}
const replyQuote = createReplyQuote({context:replyContext, currentRow:id => rendered.get(id), input:textInput,
  changed:updateComposer, available:c => interactions.quoteAvailable(c)});
const contextActions = batches.context;
const senderRuns = createSenderRuns(messagesElement, {
  request:authenticatedFetch, message:id => rendered.get(id)?.message, profile:id => senderProfiles.get(id),
  resolveNode: node => timelineVirtualizer?.resolve(node) || node,
  suspended: article => timelineVirtualizer?.isSuspended(article) || false,
  agentIcon:() => createIcon(AGENT_ICON_PATHS, 'device-icon agent-icon'), openProfile:openProfileViewer,
});
timelineVirtualizer = createTimelineVirtualizer(messagesElement, {
  nodes: () => Array.from(rendered.values(), row => row.article),
  visible: () => chatVisible() && !imageGallery,
  enabled: () => !selectingMessages,
  // Only image presentation needs a DOM window for this cache. Keep existing
  // text/file-card behavior (including browser Find and embedded content).
  pinned: article => !article.querySelector('.message-image') || editor?.article === article || replyQuote.state?.row?.article === article,
  beforeSuspend: article => Array.from(article.querySelectorAll('.message-image'), figure => ({
    figure, message:pendingImages.get(figure), rect:figure.getBoundingClientRect(),
  })),
  suspend(article, figures) {
    article.querySelector(':scope > .sender-mark')?.remove();
    for (const {figure,message,rect} of figures || []) {
      if (message) suspendedFigures.set(figure,message);
      if (rect.width > 0 && rect.height > 0) {
        figure.style.width = rect.width + 'px';
        figure.style.aspectRatio = rect.width + ' / ' + rect.height;
      }
      figure.querySelector('img')?.removeAttribute('src');
      disposeFigure(figure,false);
    }
  },
  resume(article) {
    for (const figure of article.querySelectorAll('.message-image')) {
      const message = suspendedFigures.get(figure);
      if (!message) continue;
      suspendedFigures.delete(figure);
      pendingImages.set(figure,message);
      figure.classList.add('is-loading'); figure.setAttribute('aria-busy','true');
      imageObserver.observe(figure);
    }
  },
  changed: () => senderRuns.refresh(),
});
const searchButton = document.querySelector('#chat-search'), searchPage = document.querySelector('#search-page');
const messageSearch = createMessageSearch({
  queryChanged: () => retireResultContext(document.querySelector('#search-results')),
  isActive: () => localGate.open && currentDevice && activeView === 'search' && !searchPage.hidden,
  fetchPage: (params, signal) => readSearchJSON('/api/v1/search?' + new URLSearchParams(params), signal),
  hydrate: page => favorites.seedSearch({...page, messages:page.messages.filter(m => !staleSearchHit(m)),
    favorite_changes:page.favorite_changes?.filter(c => !page.messages.some(m => m.id === c.id && staleSearchHit(m)))}),
  addStar: favorites.addStar, isStale: staleSearchHit, goToMessage: openSearchMessage, tagName: id => messageTags.tagName(id), observeProfiles: followSenderProfiles,
});

const TYPE_FILTERS = Object.freeze({media:'Media', document:'Files', link:'Links', music:'Music', voice:'Voice', gif:'GIFs'});
const typeFilterButton = document.querySelector('#timeline-filter'), filterResetButton = document.querySelector('#timeline-filter-reset');
let restoreChatPosition = null;
const timelineFilter = createTimelineFilter({
  isActive: () => currentDevice && localGate.open && timelines.ready && activeView === 'timeline' && !conversationElement.hidden,
  // Repeated values are alternatives within one filter; the two filters intersect.
  fetchPage: ({kinds, tags, ...params}, signal) => {
    if (pager.opening) throw new Error('The timeline is still opening. Try again.');
    return readSearchJSON('/api/v1/search?' + new URLSearchParams([
      ...(kinds.length ? kinds : ['all']).map(kind => ['kind', kind]),
      ...tags.map(tag => ['tag', tag]), ...Object.entries(params)]), signal);
  },
  hydrate: page => favorites.seedSearch({...page, messages:page.messages.filter(m => !staleSearchHit(m)), favorite_changes:page.favorite_changes?.filter(c => !page.messages.some(m => m.id === c.id && staleSearchHit(m)))}), isStale: staleSearchHit, reveal: openTimelineOriginal, observeProfiles: followSenderProfiles,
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


const exportButton=document.querySelector('#export-button'), exportPage=document.querySelector('#export-page');
const exportManager=FerryExport.manager({
  previewThumbnail: (message, signal) => readMessageThumbnail(message, signal),
  session:()=> localGate.open && currentDevice && activeView==='export' && authController.signal,
  request:async(path,signal,method='GET')=>{
    const response=await authenticatedFetch(path,{method,cache:'no-store',signal});
    signal.throwIfAborted();
    if(response.status===401)connectionLost();
    if(response.status!==(method==='POST'?201:200)){
      if(response.status===409)throw new Error('The timeline changed. Retry for a fresh export.');
      throw new Error('Request failed ('+response.status+').');
    }
    return response;
  },
});
exportButton.addEventListener('click',()=>selectView('export'));
document.querySelector('#export-back').addEventListener('click',()=>{selectView('timeline');exportButton.focus({preventScroll:true});});

function voiceSession() {
  return currentDevice && localGate.open && timelines.ready && activeView === 'timeline' && !document.hidden &&
    chatVisible() && !selectingMessages && !editor && !sendProgress && !interactions.attachmentsLocked &&
    !document.querySelector('dialog[open]') && authController.signal;
}
const voice = createVoiceRecorder({session:voiceSession, report:setAttachmentError, changed:updateComposer,
  beforeStart() {
    setAttachmentMenuOpen(false);
    FerryMedia.stop(); pauseTiles();
  },
  stage(file, duration = '') { voiceFiles.set(file, duration); stageAttachments([file]); sendButton.focus({preventScroll:true}); },
});

// Include the unsent recordings in the same one-player handoff as sent attachments.
document.addEventListener('play', event => {
  const chip = event.target.closest?.('.file-chip');
  if (chip) { FerryMedia.stop(); pauseTiles(event.target); }
  else if (event.target.closest?.('ferry-media')) pauseTiles();
}, true);


const activeWrites = new Set(), recoveryURLs = [];
const timelineProblem = document.querySelector('#timeline-problem');
const recovery = document.querySelector('#timeline-recovery'), drafts = document.querySelector('#timeline-drafts');
const composerDraftStatus = document.querySelector('#composer-draft-status');
const composerDraft = createComposerDraft({input:textInput, report(text) {
  composerDraftStatus.textContent = text; composerDraftStatus.hidden = !text;
}});
const timelines = createTimelines({
  deviceID: () => currentDevice?.id,
  session: () => currentDevice && localGate.open && authController.signal,
  request: authenticatedFetch, lostSession: () => connectionLost(),
  dirty: () => !!(textInput.value || attachmentQueue.childElementCount || editor || !recovery.hidden || replyQuote.state || interactions.unresolved || forwarding.unresolved),
  saveDraft: () => composerDraft.flush(),
  leaveDirty: () => !!(composerDraft.unsaved || attachmentQueue.childElementCount || editor || !recovery.hidden || replyQuote.state || interactions.unresolved || forwarding.unresolved),
  draftState: () => [confirmationVisit, textInput.value, editor, editor?.input.value, replyQuote.state?.key, interactions.unresolved, !recovery.hidden,
    ...attachmentQueue.children, ...drafts.children, ...Array.from(drafts.querySelectorAll('textarea'), area => area.value)],
  busy: () => !!(voice.busy || interactions.busy || forwarding.busy || sendProgress || sendingText || editor?.request || recallingSelection || selectionActions.busy || activeWrites.size || exportManager.busy),
  ordinary: () => localAI.managed ? false : localAI.ordinary || null, disabledRoom: () => localAI.disabledRoom,
  onListChange: () => { localAI.syncOpen(); syncAutoCleanup(); messageTags.timelinesChanged(); notifications.catalogChanged(); forwarding.catalogChanged(); },
  onReadyChange() { selectView(activeView); },
  onLost() { preserveUnsent(); selectView('timeline'); resetRoomContent(); },
  onClear(count) {
    if (!localAI.ordinary) { localAI.invalidate(); void localAI.refresh(); }
    invalidateConfirmation(); resetTimelineFilter(); restoreChatPosition = null;
    historyError = ''; pager.cleared();
    batches.clearActions(); messageSearch.reset(); exportManager.reset();
    setRecallResult(`Cleared ${count} ${count === 1 ? 'message' : 'messages'}.`);
    selectView('timeline'); void loadMessages(); textInput.focus({preventScroll: true});
  },
});

const expiryComposer = createExpiryComposer({canChoose: () => !!currentDevice && timelines.ready && localAI.ordinary && !selectingMessages && !sendProgress && !sendingText && chatVisible()});
const autoCleanup = createAutoCleanup({
  session: () => currentDevice && localGate.open && timelines.ready && authController.signal,
  request: authenticatedFetch, lostSession: () => connectionLost(),
  timeline: () => timelines.managed ? {id: timelines.id, name: timelines.name, retention: timelines.retention} : null,
  noted: (id, seconds) => timelines.noteRetention(id, seconds),
  fallbackFocus: () => chatMenu.button.closest('[hidden]') ? textInput : chatMenu.button,
});
function syncAutoCleanup() {
  autoCleanup.sync(!messagesElement.hidden && timelines.managed && !selectingMessages, selectingMessages);
  notifications.syncMenu();
  chatMenu.sync();
}

const pager = createTimelinePager({
  session: () => localGate.open && currentDevice && timelines.ready && (!document.hidden || notifications.followsOpen) && authController.signal,
  read: (path, signal) => FerryTransfer.bounded(signal, s => readCurrentOriginals(path, s)), favoriteQuery: () => favorites.query() + messageTags.query(),
  applyHistory, applyFeed, captureAnchor: captureTimelineAnchor, changed: updateHistoryControls,
  failed(reason, older) {
    if (older) { historyError = `Could not load older messages: ${reason}`; return; }
    connectionElement.textContent = 'Offline';
    connectionError = reason; favorites.failed(reason); renderStatus();
  },
});

const historyMotion = createHistoryPrefetch({
  measure: () => !pager.before || !chatVisible() ? null : {y: Math.max(0, -messagesElement.getBoundingClientRect().top),
    viewport: window.visualViewport?.height || window.innerHeight, extent: document.documentElement.scrollHeight},
  canLoad: () => pager.before && !pager.busy && !historyError && !document.hidden && !imageGallery && !document.querySelector('dialog[open]'),
  load: loadHistoryPage,
});


const serverNotice = document.getElementById('server-notice'), ordinaryNotice = serverNotice.textContent;
const localAI = createLocalAI({
  session: () => currentDevice && localGate.open && authController.signal, room: () => timelines.id,
  settingsOpen: () => currentDevice && activeView === 'settings' && !settingsPage.hidden && localGate.open,
  request: authenticatedFetch, lostSession: () => connectionLost(),
  listed: timelines.listed, bindingChanged: timelines.bindingChanged,
  refreshTokens: () => integrations.refreshSummary(true),
  openRoom(id, status) {
    const visit = confirmationVisit, revision = localAI.bridgeRevision;
    const current = () => visit === confirmationVisit && activeView === 'settings' && !settingsPage.hidden &&
      localAI.bridgeTimeline === id && localAI.bridgeRevision === revision && localAI.disabledRoom !== id;
    if (timelines.openManaged(id, status, current)) selectView('timeline');
  },
  changed() {
    welcomeText.textContent = localAI.managed ? 'Write to your AI connector, or type / for its commands. Then press Send.' : ordinaryWelcome;
    welcomeConnectButton.hidden = !!localAI.managed;
    serverNotice.textContent = localAI.managed ? 'Shared on Ferry. The AI connector receives submitted turns and may forward them to a connected service.' :
      localAI.ordinary ? ordinaryNotice : 'Shared on this Ferry server.';
    integrations.bindingChanged(); updateComposer();
  },
});
const interactions = createTimelineInteractions({
  quote:replyQuote, context:replyContext, input:textInput, send:sendButton, changed:updateComposer,
  currentRow:id => rendered.get(id), request:authenticatedFetch, lostSession:() => connectionLost(),
  recheck() { localAI.invalidate(); void localAI.refresh(); },
  upload:uploadMediaFile, fileError:fileSizeError, recalled:id => retracted.has(id),
  captureFiles() {
    const chips = Array.from(attachmentQueue.children), images = captureImageSendResults(chips);
    return {files:chips.map(chip => queuedFiles.get(chip)), clear:() => chips.forEach(chip => chip.remove()),
      confirmed:(ack, index) => images.confirm(chips[index], ack), report:images.show,
      current:() => attachmentQueue.childElementCount === chips.length && chips.every((chip,i) => attachmentQueue.children[i] === chip)};
  },
  prefill(text) { textInput.value = text; composerDraft.edited(); resizeComposer(); updateComposer(); },
  captureDraft: draft => typeof draft === 'string' && draft === textInput.value ? composerDraft.capture() : null,
  accepted(draft, snapshot) {
    if (draft !== undefined && composerDraft.confirmed(snapshot)) resizeComposer();
    rememberSent(sendPlace, {}); void pager.refresh();
  },
});

const notifications = createNotifications({
  session: () => currentDevice && localGate.open && timelines.ready && authController.signal,
  room: () => timelines.id, rooms: () => timelines.rooms, managed: () => localAI.bridgeTimeline,
  menuVisible: () => activeView === 'timeline' && !messagesElement.hidden && !selectingMessages,
  menuChanged: () => chatMenu.sync(),
  request: authenticatedFetch, lostSession: () => connectionLost(),
  open(target) {
    if (document.querySelector('dialog[open]')) return; // Never act under a modal.
    // Like the sidebar's Timeline item, except that a running export keeps its page.
    if (target === timelines.id) { if (activeView !== 'timeline' && !exportManager.busy) selectView('timeline'); return; }
    // The same native control and review (unsent work, busy transfers) as choosing the name.
    const select = document.querySelector('#timeline-select');
    select.value = target; select.dispatchEvent(new Event('change'));
  },
});

const forwarding = createMessageForwarding({
  session: () => currentDevice && localGate.open && timelines.ready && authController.signal,
  room: () => timelines.id, rooms: () => timelines.rooms, aiSupported: () => supportsLocalAI, copySupported: () => supportsMessageForward,
  request: authenticatedFetch, lostSession: () => showAccess('This device is no longer connected.'),
  canOpen: selected => messageViewVisible() && !document.hidden && (!selectingMessages || selected) && !editor && !recallingSelection && !selectionActions.busy,
  source: id => activeMessageRows().get(id)?.message, report: text => setRecallResult(text), changed: () => renderRecallToolbar(),
  permission: cap => notifications.agentTurn(cap),
});

function forwardControl(row) {
  const {message, article} = row;
  const button = actionButton('Forward', ['M9 10h-4v10M5 15c0-5 4-8 9-8V3l7 6-7 6v-4c-4 0-7 1-9 4']);
  button.classList.add('forward-action'); button.dataset.forwardId = message.id; button.hidden = !forwarding.available(message);
  button.addEventListener('click', () => {
    if (!actionRowIsCurrent(row) || selectingMessages) return;
    const visit = confirmationVisit;
    forwarding.open(row.message, article, {isCurrent: () => visit === confirmationVisit && messageViewVisible()});
  });
  return button;
}

searchButton.addEventListener('click', () => { selectView('search'); document.querySelector('#search-query').focus(); });
document.querySelector('#search-back').addEventListener('click',()=>{selectView('timeline');searchButton.focus({preventScroll:true});});

document.querySelector('#favorites-back').addEventListener('click',()=>{selectView('timeline');favoritesButton.focus({preventScroll:true});});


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
  edit: ["M16 3l5 5", "M4 16L16 4a2.1 2.1 0 0 1 3 3L7 19l-4 1z"],
  save: ["M12 3v12m-5-5 5 5 5-5", "M4 16v4h16v-4"],
  favorite: ["m12 3 2.8 5.7 6.2.9-4.5 4.4 1.1 6.2L12 17.3l-5.6 2.9 1.1-6.2L3 9.6l6.2-.9z"],
  recall: ["M4 7h16", "M10 11v6", "M14 11v6", "M5 7l1 12a2 2 0 0 0 2 2h8a2 2 0 0 0 2-2l1-12", "M9 7V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v3"],
});

// The shared popup must stay visible when its toolbar moves to a result page.
document.querySelector('#app-shell').append(document.getElementById('selection-actions-menu'));
const selectionActions = createSelectionActions({
  context: () => ({selected:selectingMessages,
    active:selectingMessages && confirmationIsCurrent(confirmationVisit, authGeneration) && messageViewVisible(),
    session:localGate.open && currentDevice && authController.signal, visit:confirmationVisit, blocked:recallingSelection || !!editor}),
  selectedRows: selectedMessageRows,
  live: actionRowIsCurrent,
  favorites, tags:messageTags, forwarding, copy:copyToClipboard,
  selectionChanged, changed:renderRecallToolbar, report:setRecallResult,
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
  imagePreviewCache.pause();
  invalidateConfirmation();
  authGeneration++; authController.abort(); authController = new AbortController();
  activeWrites.clear(); interactions.reset(); localAI.invalidate();
  imageGallery?.close(); FerryLinkPreview.reset(); favorites.reset(); messageTags.reset(); messageSearch.reset(); exportManager.reset();
  resetTimeline(); setAttachmentMenuOpen(false); expiryComposer.reset(); autoCleanup.close(false);
  sendProgress = sendResult = imageSendNotice = activityStatus = connectionError = sendError = attachmentError = ''; sendingText = false;
  updateComposer(); renderStatus();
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

function invalidateConfirmation() {
  forwarding.reset();
  selectionActions.reset();
  chatMenu.close(false);
  contextActions.close();
  for (const {layout} of resultLists.values()) layout.clearActions();
  confirmationVisit += 1;
  cancelConfirmation();
}

function confirmationIsCurrent(visit, generation) {
  return localGate.open && visit === confirmationVisit && generation === authGeneration &&
    currentDevice && deviceToken && (storageError || deviceToken === readStoredToken()) &&
    !authController.signal.aborted && !document.hidden &&
    messageViewVisible();
}

function resetTimeline() {
  timelineVirtualizer.reset();
  replyQuote.reset(); senderRuns.reset(); interactions.reset(); agentProgress.reset();
  FerryMedia.stop();
  FerryLinkPreview.reset();
  exportManager.reset();
  resetTimelineFilter(); restoreChatPosition = null;
  historyError = ""; initialNeedsBottom = holdsNewest = gliding = false; touchY = null; pager.reset(supportsHistory);
  imageGallery?.close();
  favorites.reset(); messageTags.reset(); messageSearch.reset(); currentEdits.clear(); batches.reset();
  closeEditor();
  editCursor = 0;
  supportsEdit = false;
  invalidateConfirmation();
  cursor = 0;
  retractionCursor = 0;
  retracted.clear();
  rendered.clear();
  messageData.clear(); senderProfiles.clear();
  for (const objectURL of messageImages.values()) URL.revokeObjectURL(objectURL);
  messageImages.clear();
  imageObserver.disconnect();
  for (const request of imageRequests.values()) request.abort();
  imageRequests.clear(); coveredFigures.clear();
  messagesElement.replaceChildren();
  resetMessageSelection();
  welcome.hidden = false;
  // The guide belongs to a timeline known to be empty, not one still loading.
  welcomeGuide.hidden = true;
}

// The Server's per-file limit; a file over it is refused before it joins the queue.
let serverFileLimit = FerryFileLimit.defaultBytes;
// The Server's link preview switch, read with the session and from Settings.
let serverLinkPreviews = false;
let supportsImageLimit = false;
let serverImageLimit = FerryImageLimit.defaultBytes;

function fileSizeError(file) {
  return file.size > serverFileLimit ? `“${file.name}” is too large. The limit on this server is ${FileLimitFormat.format(serverFileLimit)} per file.` : "";
}

function setAttachmentError(message) {
  sendResult = imageSendNotice = "";
  attachmentError = message;
  renderStatus();
}

// Picking, dropping and pasting only add to the queue; nothing is sent until Send.
function stageAttachments(files) {
  if (!localGate.open || document.hidden || !currentDevice || !timelines.ready || sendProgress || interactions.attachmentsLocked || voice.busy || !chatVisible() || !files.length) return;
  let firstError = "";
  let rejected = 0;
  const joining = attachmentQueue.childElementCount > 0;
  for (const file of files) {
    const error = localAI.ordinary && fileSizeError(file);
    if (error) {
      if (!rejected) firstError = error;
      rejected++;
      continue;
    }
    const chip = attachmentTemplate.content.firstElementChild.cloneNode(true);
    const name = chip.querySelector(".file-name");
    name.textContent = chip.title = file.name;
    chip.querySelector(".file-size").textContent = voiceFiles.has(file) ? "Voice" : formatSize(file.size);
    chip.querySelector(".remove-file").setAttribute("aria-label", `Remove ${file.name}`);
    queuedFiles.set(chip, file);
    attachmentQueue.append(chip);
  }
  setAttachmentError(firstError + (rejected > 1 ? ` ${rejected} files were not added.` : ""));
  setAttachmentMenuOpen(false);
  updateComposer();
  if (joining) attachmentQueue.scrollLeft = attachmentQueue.scrollWidth;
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
  if (open) Array.from(attachmentMenu.children).find(item => !item.disabled && item.getClientRects().length)?.focus();
}

// The toggle changes only the layout: the view, draft and selection stay as
// they are. On desktop it switches between labels and an icon rail, remembered
// in this browser. At 640 px or less the rail is the resting layout, and
// expanding it opens a temporary overlay that leaves that choice alone.
function createSidebar() {
  const toggle = document.querySelector("#sidebar-toggle");
  const shade = document.querySelector("#sidebar-shade");
  const footer = createServerFooter(sidebar, {
    preferences: browserSettings.values,
    session: () => currentDevice && localGate.open && deviceToken && (storageError || deviceToken === readStoredToken()) ? `${authGeneration}:${deviceToken}` : null,
    online: () => currentDevice && localGate.open && !sidebar.hidden,
    request: authenticatedFetch,
  });
  const narrow = window.matchMedia("(max-width: 640px)");
  const key = "ferry.sidebar.collapsed";
  let collapsed = false;
  let drawer = false;
  try {
    collapsed = localStorage.getItem(key) === "true";
  } catch {
    // Without storage the choice lasts for this tab only.
  }

  function render() {
    const compact = narrow.matches ? !drawer : collapsed;
    document.body.classList.toggle("compact-sidebar", compact);
    shade.hidden = !drawer;
    const action = compact ? "Expand sidebar" : "Collapse sidebar";
    toggle.setAttribute("aria-expanded", String(!compact));
    toggle.setAttribute("aria-label", action);
    toggle.title = action;
    footer.layout(compact);
    const chooser = document.getElementById('timeline-chooser'), overview = document.getElementById('timeline-overview');
    if (compact) overview.prepend(chooser);
    else document.getElementById('timeline-switcher').before(chooser);
  }
  function reset() {
    drawer = false;
    render();
  }
  function closeDrawer() {
    reset();
    toggle.focus({ preventScroll: true });
  }

  toggle.addEventListener("click", () => {
    if (narrow.matches) {
      drawer = !drawer;
    } else {
      collapsed = !collapsed;
      try {
        localStorage.setItem(key, String(collapsed));
      } catch {
        // Still applies to this tab.
      }
    }
    render();
  });
  narrow.addEventListener("change", reset);
  // Another tab of this browser changed the desktop choice.
  window.addEventListener("storage", (event) => {
    if (event.key !== key && event.key !== null) return;
    collapsed = event.newValue === "true";
    if (!narrow.matches) render();
  });
  shade.addEventListener("click", closeDrawer);
  // Choosing a destination closes the overlay and keeps that destination focused.
  sidebar.addEventListener("click", (event) => {
    if (drawer && event.target.closest("nav button")) reset();
  });
  // The overlay is a disclosure, not a focus trap: tabbing back to the page closes it.
  document.addEventListener("focusin", (event) => {
    if (drawer && event.target !== shade && !sidebar.contains(event.target)) reset();
  });

  // Footer disclosures keep the existing Escape-before-drawer behavior.
  document.addEventListener("keydown", (event) => {
    if (event.key !== "Escape" || event.defaultPrevented || document.querySelector("dialog[open]")) return;
    if (footer.dismiss()) { /* The first Escape closes the footer. */ }
    else if (drawer) closeDrawer();
    else return;
    event.preventDefault();
  });

  render();
  return { reset, footer };
}

function connectionLost() {
  composerDraft.retire();
  showAccess("This device is no longer connected.");
}

function showAccess(message = "", clearCredential = true, passwordRequired = false) {
  if (clearCredential) void imagePreviewCache.retire(); else imagePreviewCache.pause();
  if (clearCredential) composerDraft.detach(!!storageError || deviceToken === readStoredToken());
  else composerDraft.pause();
  replyQuote.reset(); senderRuns.reset(); interactions.reset(); notifications.reset(); supportsReplies = supportsReplyGroups = false;
  expiryComposer.reset(); autoCleanup.close(false);
  timelines.disconnect(); discardRecovery(); activeWrites.clear();
  tagsPage.hidden = true;
  favorites.reset(); messageTags.reset(); favoritesPage.hidden = true; messageSearch.reset(); searchPage.hidden = true;
  closeEditor();
  supportsEdit = supportsMessageForward = false;
  stopDeviceReads();
  sidebarLayout.footer.clear();
  localGate.clearPasswords();
  accessPasswordInput.value = "";
  accessForm.querySelector("button[type=submit]").disabled = false;
  invalidateConfirmation();
  accessSettings.close();
  fileLimitSettings.disconnect();
  imageLimitSettings.disconnect();
  linkPreviewSettings.clear();
  photoCrop.discard();
  profiles.reset();
  supportsProfiles = false;
  serverFileLimit = FerryFileLimit.defaultBytes;
  supportsImageLimit = false; serverImageLimit = FerryImageLimit.defaultBytes;
  serverLinkPreviews = false;
  FerryLinkPreview.reset();
  exportManager.reset(); exportPage.hidden=true;
  authController.abort();
  authController = new AbortController();
  authGeneration += 1;
  sendPlace = lastScroll = null;
  currentDevice = null; localAI.reset(false);
  sendProgress = sendResult = imageSendNotice = "";
  sendingText = false;
  resetMessageSelection();
  setAttachmentMenuOpen(false);
  if (clearCredential) {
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
  sidebar.hidden = true;
  sidebarLayout.reset();
  passwordField.hidden = !passwordRequired;
  // Behind a deployer's TLS proxy the page itself is HTTPS, and the warning
  // would be false.
  httpNotice.hidden = location.protocol === "https:";
  conversationElement.hidden = true;
  devicesPage.hidden = true;
  settingsPage.hidden = true;
  composerShell.hidden = true;
  deviceButton.hidden = true;
  settingsButton.hidden = true;
  connectionElement.textContent = passwordRequired ? "Password required" : "Connect";
  accessError.textContent = message;
  connectionError = "";
  agentProgress.sync();
}

function selectView(view) {
  if (view === 'tags' && !preferences['show-tags']) view = 'timeline';
  if (view !== 'settings') integrations.close();
  if (view !== activeView) {
    imageGallery?.close();
    for (const request of imageRequests.values()) request.abort();
  }
  if (!localGate.open) return;
  if (view !== activeView) {
    const chatBatch = recallingSelection && recallAttempt?.list === messagesElement;
    invalidateConfirmation(); if (!chatBatch) resetMessageSelection(); batches.clearActions();
  }
  if (view !== "timeline") { closeEditor(); pager.leave(); resetTimelineFilter(); restoreChatPosition = null; }
  activeView = view;
  const connected = Boolean(currentDevice);
  const roomActive = connected && timelines.ready;
  const timelineActive = roomActive && view === "timeline";
  timelineProblem.hidden = !connected || timelines.ready || view !== 'timeline';
  const devicesActive = connected && view === "devices";
  const settingsActive = connected && view === "settings";
  const exportActive=roomActive && view==='export';
  exportPage.hidden=!exportActive;if(!exportActive)exportManager.stop();
  exportButton.classList.toggle('is-active',exportActive);
  if(exportActive)exportButton.setAttribute('aria-current','page');else exportButton.removeAttribute('aria-current');
  searchPage.hidden = !(roomActive && view === "search");
  if (view !== "search") messageSearch.leave();
  favoritesPage.hidden = !(roomActive && view === "favorites" && preferences["show-favorites"]);
  const tagsActive = roomActive && view === "tags";
  if (tagsPage.hidden === tagsActive) { tagsPage.hidden = !tagsActive; messageTags.pageChanged(); }
  tagsButton.classList.toggle("is-active", tagsActive);
  if (tagsActive) tagsButton.setAttribute("aria-current", "page");
  else tagsButton.removeAttribute("aria-current");
  const composerWasHidden = composerShell.hidden;
  conversationElement.hidden = !timelineActive;
  timelineVirtualizer.refresh();
  composerShell.hidden = !timelineActive || timelineFilter.active;
  if (composerWasHidden && !composerShell.hidden) showComposer();
  devicesPage.hidden = !devicesActive;
  if (!devicesActive) stopDeviceReads();
  settingsPage.hidden = !settingsActive;
  timelineButton.classList.toggle("is-active", timelineActive);
  deviceButton.classList.toggle("is-active", devicesActive);
  settingsButton.classList.toggle("is-active", settingsActive);
  if (timelineActive) timelineButton.setAttribute("aria-current", "page");
  else timelineButton.removeAttribute("aria-current");
  if (devicesActive) deviceButton.setAttribute("aria-current", "page");
  else deviceButton.removeAttribute("aria-current");
  if (settingsActive) {
    renderSettingsExample();
    settingsButton.setAttribute("aria-current", "page");
    void accessSettings.open();
    void fileLimitSettings.load();
    void imageLimitSettings.load();
    renderTimeDisplay();
    void linkPreviewSettings.load();
    void profiles.open();
    void localAI.refresh();
    localGate.settings();
  } else {
    settingsButton.removeAttribute("aria-current");
    accessSettings.close();
    fileLimitSettings.clear();
    imageLimitSettings.clear();
    linkPreviewSettings.clear();
    photoCrop.discard();
    profiles.close();
    localGate.clearPasswords();
  }
  favorites.viewChanged();
  renderRecallToolbar();
  updateComposer();
  syncLinkPreviews();
  syncFilterControls();
  notifications.syncMenu();
  historyMotion.sync();
  updateJumpToBottom();
}

async function showApp(device, maxFileBytes, headers, linkPreviews, maxImageBytes) {
  if (!localGate.open || document.hidden || !storageError && deviceToken !== readStoredToken()) return;
  stopDeviceReads();
  sidebarLayout.footer.clear();
  photoCrop.discard();
  profiles.reset();
  supportsReplies = headers?.get("X-Ferry-Replies") === "1";
  supportsReplyGroups = headers?.get("X-Ferry-Reply-Groups") === "1";
  supportsProfiles = headers?.get("X-Ferry-Sender-Names") === "1" && headers?.get("X-Ferry-Sender-Photos") === "1";
  invalidateConfirmation();
  FerryLinkPreview.reset();
  exportManager.reset(); exportPage.hidden=true;
  authController.abort();
  authController = new AbortController();
  authGeneration += 1;
  sendPlace = lastScroll = null;
  currentDevice = device;
  imagePreviewCache.connect(device.id, headers?.get("X-Ferry-Image-Previews") === "1");
  supportsLocalAI = headers?.get("X-Ferry-Local-AI") === "1";
  supportsMessageForward = headers?.get("X-Ferry-Message-Forward") === "1";
  composerDraft.open(device.id, timelines.id); resizeComposer();
  localAI.reset(supportsLocalAI);
  supportsHistory = headers?.get("X-Ferry-History") === "1";
  pager.reset(supportsHistory);
  void profiles.connect();
  serverFileLimit = FileLimitFormat.valid(maxFileBytes) ? maxFileBytes : 64 * 1024 * 1024;
  supportsImageLimit = headers?.get("X-Ferry-Image-Limit") === "1";
  serverImageLimit = FerryImageLimit.valid(maxImageBytes) ? maxImageBytes : FerryImageLimit.defaultBytes;
  renderImageLimitHint();
  serverLinkPreviews = linkPreviews === true;
  supportsPreviewDismissal = headers?.get('X-Ferry-Preview-Dismissal') === '1';
  supportsTextHistory = headers?.get('X-Ferry-Text-History') === '1';
  document.querySelector("#auto-youtube-thumbnails").disabled = !serverLinkPreviews;
  renderYouTubeAvailability(serverLinkPreviews);
  sendProgress = sendResult = imageSendNotice = "";
  sendingText = false;
  activityStatus = "";
  connectionError = "";
  accessElement.hidden = true;
  sidebar.hidden = false;
  deviceButton.hidden = false;
  settingsButton.hidden = false;
  currentDeviceElement.textContent = `Current device: ${device.name}`;
  connectionElement.textContent = "Local";
  accessError.textContent = "";
  interactions.reset();
  if (!localAI.ordinary) await localAI.refresh();
  if (currentDevice !== device || !localGate.open) return;
  await timelines.connect(headers?.get('X-Ferry-Timelines') === '1');
  if (currentDevice !== device || !localGate.open) return;
  if (!timelines.ready && textInput.value) preserveUnsent();
  if (activeView === "devices") void openDevices();
  else selectView(activeView);
  updateComposer();
  renderStatus();
  void sidebarLayout.footer.poll();
  checkSavedImagePreviews();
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
  const write = options.method && !['GET', 'HEAD'].includes(options.method) && !url.pathname.endsWith('/link-preview') && !url.pathname.endsWith('/image-previews/validate') ? Symbol() : null;
  if (write) activeWrites.add(write);
  try {
    const {transport = fetch, ...request} = options;
    request.signal ||= authController.signal;
    const response = await transport(url.href, { ...request, headers, mode: "same-origin", redirect: "error" });
    if (scoped && response.status === 404 && !identity.aborted && !options.signal?.aborted) {
      const error = await responseError(response.clone());
      if (error.code === 'timeline_not_found' && !identity.aborted && !options.signal?.aborted) timelines.contentMissing();
    }
    return response;
  } finally { if (write) activeWrites.delete(write); }
}

function setStatus(message, error = false) {
  statusElement.textContent = message;
  statusElement.classList.toggle("error", error);
}

// The privacy notice lives behind Local in the sidebar; this line is only for
// what is happening now, and stays empty otherwise.
function renderStatus() {
  const error = attachmentError || sendError || storageError || connectionError;
  const result = [error || activityStatus || sendResult, imageSendNotice].filter(Boolean).join(' ');
  setStatus(uploadState ? '' : sendProgress || result, !sendProgress && Boolean(error));
  renderUpload();
}

// Every queue entry belongs to one report, retained by the unsent tail on retry.
// Counting validated IDs avoids turning an uncertain or repeated receipt into a success.
function captureImageSendResults(chips) {
  const fresh = new Set();
  for (const chip of chips) if (!queuedImageResults.has(chip)) queuedImageResults.set(chip, fresh);
  const groups = new Set(chips.map(chip => queuedImageResults.get(chip)));
  return {
    confirm(chip, message) {
      if (chip && FerryImageLimit.sentAsFile(queuedFiles.get(chip), message)) queuedImageResults.get(chip).add(message.id);
    },
    show() {
      imageSendNotice = FerryImageLimit.notice([...groups].reduce((count, ids) => count + ids.size, 0));
      renderStatus();
    },
  };
}

// The file in flight is the first tile, and the ring on it is that file's own progress.
function renderUpload() {
  const upload = uploadState;
  composer.classList.toggle("is-uploading", !!upload);
  sendProgressBox.hidden = sendCancelButton.hidden = !upload;
  if (!upload) return;
  const label = `Sending ${upload.index + 1} of ${upload.total}: ${upload.name}`;
  if (sendProgressLabel.textContent !== label) sendProgressLabel.textContent = label;
  const ring = attachmentQueue.querySelector(".file-progress"), percent = Math.floor(upload.part * 100);
  ring?.setAttribute("aria-valuenow", percent);
  ring?.lastElementChild.setAttribute("stroke-dasharray", `${upload.part} 1`);
  sendCancelButton.disabled = Boolean(sendCancel?.signal.aborted);
}
sendCancelButton.addEventListener('click', () => {
  if (!sendCancel || sendCancel.signal.aborted) return;
  sendCancel.abort(); renderUpload();
});

// A photo or video fills its tile once the browser can show it, and a recording
// can be played there. Anything else, or a picture it cannot read, stays a name.
function previewTile(chip) {
  const file = queuedFiles.get(chip), recorded = voiceFiles.has(file);
  const kind = recorded ? "audio" : canPreviewImage(file.type, file.size) ? "img" : file.type.toLowerCase().startsWith("video/") ? "video" : "";
  if (!kind) return tilePreviews.set(chip, () => {});
  const media = document.createElement(kind), url = URL.createObjectURL(file);
  media.className = "file-preview";
  if (recorded) {
    const play = chip.querySelector(".file-play"), time = play.querySelector(".file-time"), length = voiceFiles.get(file);
    const show = () => {
      play.classList.toggle("is-playing", !media.paused);
      play.setAttribute("aria-label", `${media.paused ? "Play" : "Pause"} ${file.name}`);
      time.textContent = media.error ? "Can’t play" : !media.paused || !(length || Number.isFinite(media.duration)) ? FerryMedia.clock(media.currentTime) : length || FerryMedia.clock(media.duration);
    };
    for (const type of ["loadedmetadata", "play", "pause", "timeupdate", "error"]) media.addEventListener(type, show);
    media.preload = "metadata";
    play.onclick = () => { if (media.paused) media.play().catch(show); else media.pause(); };
    play.hidden = false; show();
  } else if (kind === "video") {
    media.preload = "auto"; media.muted = media.playsInline = true;
    media.addEventListener("loadeddata", () => {
      chip.classList.add("is-picture");
      if (Number.isFinite(media.duration)) chip.dataset.length = FerryMedia.clock(media.duration);
    });
  } else {
    media.alt = ""; media.decoding = "async";
    media.addEventListener("load", () => chip.classList.add("is-picture"));
  }
  media.src = url;
  chip.prepend(media);
  tilePreviews.set(chip, () => {
    if (kind !== "img") media.pause();
    media.remove(); media.removeAttribute("src");
    if (kind !== "img") media.load();
    chip.classList.remove("is-picture"); delete chip.dataset.length; chip.querySelector(".file-play").hidden = true;
    URL.revokeObjectURL(url);
  });
}

function releaseTile(chip) {
  tilePreviews.get(chip)?.();
  tilePreviews.delete(chip);
}

// Previews exist only while the chat is on screen, so a lock or another view drops them.
function syncTiles(shown) {
  for (const chip of tilePreviews.keys()) if (!shown || !chip.isConnected) releaseTile(chip);
  if (shown) for (const chip of attachmentQueue.children) if (!tilePreviews.has(chip)) previewTile(chip);
}

function pauseTiles(except = null) {
  for (const audio of attachmentQueue.querySelectorAll("audio")) if (audio !== except) audio.pause();
}

function updateComposer() {
  voice.check();
  composer.classList.toggle('is-recording',voice.busy);
  document.getElementById('voice-record').disabled=!voiceSession();
  const count = attachmentQueue.childElementCount;
  attachmentQueue.hidden = !count;
  composer.classList.toggle("offers-send", count > 0 || !!textInput.value.trim());
  composerControls.disabled = Boolean(sendProgress) || !timelines.ready;
  textInput.disabled = voice.busy;
  sendButton.disabled = Boolean(sendProgress) || sendingText || voice.busy || (!count && !textInput.value.trim());
  syncTiles(!!currentDevice && activeView === 'timeline' && chatVisible() && !document.hidden);
  expiryComposer.sync(selectingMessages || !localAI.ordinary);
  syncFilterDisabled();
  // A reply takes no files, but on a narrow composer "+" also sets its expiry.
  choosePhotosButton.disabled = chooseFilesButton.disabled = interactions.attachmentsLocked;
  attachButton.disabled = !!(sendProgress || sendingText || interactions.attachmentsLocked &&
    (chooseExpiryButton.hidden || !composer.classList.contains('is-compact')));
  const locked = !!sendProgress || voice.busy || interactions.attachmentsLocked;
  if (locked) pauseTiles();
  for (const button of attachmentQueue.querySelectorAll('.file-play')) button.disabled = locked;
  for (const button of attachmentQueue.querySelectorAll('.remove-file')) button.disabled = interactions.attachmentsLocked;
  interactions.sync(); agentProgress.sync();
  conversationElement.classList.toggle('interactive-chat', !localAI.ordinary);
  conversationElement.classList.toggle('has-reply-quote', !!replyQuote.state);
}

// Arrange it in the same task: a wide bar must not paint once as the narrow row.
function showComposer() {
  window.arrangeComposer?.(); // composer-layout.js loads after this file and arranges on its own then.
  resizeComposer();
}

function resizeComposer(preserveEndZone = false) {
  textInput.style.height = "auto";
  textInput.style.height = `${Math.min(textInput.scrollHeight, 180)}px`;
  // Rearranging the composer must not turn the existing end zone into an older
  // reading position solely by changing its clearance.
  if (preserveEndZone === true) updateComposerClearance(true);
}

function formatSize(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 ** 3) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  return `${(bytes / (1024 ** 3)).toFixed(1)} GB`;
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
  for (const block of allReplyBlocks().filter(block => block.hasAttribute('data-group-count'))) {
    const first = rendered.get(block.dataset.replyId)?.message;
    if (first?.batch_id !== batch) continue;
    const ref = {...first, available: true, group_count: Number(block.dataset.groupCount) - 1};
    const focused = block === document.activeElement, next = replyQuoteBlock(ref);
    block.replaceWith(next);
    if (focused) (next.matches('button') ? next : next.closest('article'))?.focus({preventScroll: true});
  }
}

// Loaded timeline quotes remain current while their articles are virtualized;
// result-list membership still belongs to each mounted result surface.
function allReplyBlocks() {
  return [...new Set([...document.querySelectorAll('.reply-ref'),
    ...Array.from(rendered.values()).flatMap(row => [...row.article.querySelectorAll('.reply-ref')])])];
}
function replyBlocks(id) {
  return allReplyBlocks().filter(block => block.dataset.replyId === id);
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
    if (rendered.has(ref.id)) focusTimelineMessage(ref.id);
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


function messageFrame(message) {
  applySenderProfile(message); // Cached Favorites must not restore an older name or photo.
  const article = document.createElement("article");
  article.className = "message";
  article.classList.toggle("is-current-device", message.is_current_device === true);
  article.dataset.messageId = message.id;
  messageFrames.set(article, message);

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
  FerryTimeDisplay.stamp(time, message.created_at, "time", {title:true});
  if (message.agent === true) {
    const label = document.createElement('span'); label.textContent = 'Agent'; head.append(label);
  }
  head.append(sourceIcon, time);
  expiryBadges.attach(time, message.expires_at);
  attachTagPills(head, message);

  if (message.kind === "text") {
    if (message.reply_to) body.append(replyQuoteBlock(message.reply_to));
    const text = document.createElement('ferry-message-text');
    text.className = "message-text";
    text.textContent = message.text;
    body.append(text);
    const edited = document.createElement("span");
    edited.className = "edited-by";
    time.before(edited);
  } else if (message.kind === "file") {
    displayFile(body, message);
  } else {
    return;
  }

  article.append(head, body);
  senderRuns.frame(article, message);
  if (message.kind === 'text') paintEditedText(article, message);
  return {article, message, head, body};
}
function renderMessage(message) {
  if (!localGate.open || retracted.has(message.id)) return;
  if (rendered.has(message.id)) { receiveEdit(message); return; }
  messageData.set(message.id, message); welcome.hidden = true;
  const row = messageFrame(message); if (!row) return;
  decorateMessageActions(row);
  rendered.set(message.id, row); batches.add(row); favorites.updateRow(message.id);
  if (message.agent === true) { interactions.markup(row); agentProgress.decorate(row); }
  if (rendered.size === 1) renderRecallToolbar();
}

function decorateMessageActions(row) {
  const {article, head, message} = row;
  article.tabIndex = 0;
  article.setAttribute('aria-describedby', 'message-actions-hint');
  article.setAttribute('aria-keyshortcuts', 'Enter Shift+F10');
  const actions = document.createElement('div'); actions.className = 'message-actions';
  actions.hidden = true; actions.setAttribute('role','group'); actions.setAttribute('aria-label','Message actions');
  // Reply is placed before Forward when the menu opens.
  if (message.kind === 'text') actions.append(copyControl(row));
  else if (message.kind === 'file') {
    if (imageClipboard && canPreviewImage(message.file.media_type, message.file.size, message.file.presentation)) actions.append(copyImageControl(row));
    const save = actionButton('Save file', ACTION_ICON_PATHS.save);
    save.addEventListener('click', () => { if (actionRowIsCurrent(row)) void downloadMessageFile(row.message, article); }); actions.append(save);
  }
  actions.append(forwardControl(row));
  const choice = document.createElement('input'); choice.type = 'checkbox'; choice.className = 'recall-choice';
  choice.disabled = recallingSelection || selectionActions.busy || forwarding.opened;
  const description = message.kind === 'text' ? message.text.slice(0,80) : message.file.name;
  choice.setAttribute('aria-label', 'Select message from ' + message.sender_name + ': ' + description);
  if (article.classList.contains('is-current-device')) head.append(choice); else head.prepend(choice);
  const star = actionButton('Add to favorites', ACTION_ICON_PATHS.favorite); star.classList.add('favorite-action');
  star.addEventListener('click', () => { if (actionRowIsCurrent(row)) void favorites.toggle(row, star); });
  actions.append(star, messageTags.menuItem(() => [{id:row.message.id, article}],
    () => !selectingMessages && actionRowIsCurrent(row)));
  if (message.kind === 'text') actions.append(editControl(row));
  const select = actionButton('Select messages', ACTION_ICON_PATHS.copied);
  select.addEventListener('click', () => beginMessageSelection([row]));
  actions.append(select, retractControl(row)); article.append(actions);
}

function messageSenderID(message) {
  return message.sender_id || (message.is_current_device ? currentDevice?.id : null);
}

function applySenderProfile(message) {
  const id = messageSenderID(message), profile = senderProfiles.get(id);
  if (!profile) return;
  message.sender_id = id;
  if (Object.hasOwn(profile, 'name')) message.sender_display_name = profile.name;
  if (Object.hasOwn(profile, 'photo')) message.sender_photo = profile.photo;
}

function updateSenderProfiles(latest) {
  const changed = new Set();
  for (const [id, profile] of latest) {
    const previous = senderProfiles.get(id);
    if (previous && previous.name === profile.name && previous.photo === profile.photo) continue;
    senderProfiles.set(id, profile); changed.add(id);
  }
  if (!changed.size) return;
  // All mounted surfaces use messageFrame. A WeakMap lets us update their own
  // message object without a registry retaining removed Search/filter results.
  for (const article of new Set([...document.querySelectorAll('article.message'), ...Array.from(rendered.values(), row => row.article)])) {
    const message = messageFrames.get(article);
    if (!message || !changed.has(messageSenderID(message))) continue;
    applySenderProfile(message);
    senderRuns.frame(article, message);
  }
  senderRuns.refresh();
}

// Call only for a newly accepted API page, before mounting its rows. Cached
// redraws use the last observed profile without promoting an old snapshot.
// Confirmed local choices keep precedence over this device's delayed reads.
function followSenderProfiles(rows) {
  const latest = new Map();
  for (const row of rows) {
    if (!row.sender_id) continue;
    const profile = {name: row.sender_display_name || '', photo: row.sender_photo || ''};
    if (row.sender_id === currentDevice?.id) Object.assign(profile, latest.get(row.sender_id) || senderProfiles.get(row.sender_id));
    latest.set(row.sender_id, profile);
  }
  updateSenderProfiles(latest);
}

function removeMessage(id) {
  imagePreviewCache.forget(id);
  exportManager.invalidatePreview?.(id);
  interactions.remove(id);
  markReplyUnavailable(id);
  if (!retracted.has(id)) shrinkGroupQuotes(rendered.get(id)?.message.batch_id);
  FerryMedia.forget(id);
  FerryLinkPreview.forget(id);
  const removedRow = rendered.get(id);
  imageGallery?.removed(removedRow?.body,id);
  contextActions.removed(removedRow?.article);
  recoverDeletedEdit(id);
  retracted.add(id);
  favorites.forget(id); messageTags.forget(id); messageSearch.invalidate(id); timelineFilter.invalidate(id); currentEdits.forget(id);
  messageData.delete(id);
  const article = removedRow?.article;
  const restoreFocus = article?.contains(document.activeElement);
  let hadRow = false;
  timelineVirtualizer.mutate(() => {
    for (const figure of article?.querySelectorAll("figure") || []) disposeFigure(figure);
    article?.remove();
    if (removedRow) batches.removed(removedRow);
    hadRow = rendered.delete(id);
  });
  if (!hadRow) return;
  senderRuns.refresh();
  if (!recallingSelection && article?.querySelector(".recall-failure")) setRecallResult();
  welcome.hidden = rendered.size !== 0 || Boolean(editor);
  if (!rendered.size && chatVisible() && selectingMessages && !recallingSelection && !selectionActions.busy && !forwarding.opened) resetMessageSelection();
  else renderRecallToolbar();
  // A focused row can vanish, for example when another device recalls it.
  if (restoreFocus && activeView === "timeline") {
    (selectingMessages ? cancelSelectionButton : rendered.size ? chatMenu.button : textInput).focus({ preventScroll: true });
  }
}

function editVersion(message) {
  return Number.isSafeInteger(message?.edit_sequence) && message.edit_sequence > 0 ? message.edit_sequence : 0;
}

function paintEditedText(article, message) {
  renderPreviewText(article.querySelector('.message-body'), message);
  article.querySelector('.recall-choice')?.setAttribute('aria-label', `Select message from ${message.sender_name}: ${message.text.slice(0, 80)}`);
  const marker = article.querySelector('.edited-by');
  marker.hidden = !editVersion(message);
  marker.textContent = marker.hidden ? '' : 'Edited';
  // As with senders, the connection name stays beside a chosen one.
  const editor = message.edited_by_display_name ? `${message.edited_by_display_name} · ${message.edited_by}` : message.edited_by;
  marker.title = !marker.hidden && message.edited_by ? `Edited by ${editor}` : '';
  if (marker.title) {
    const detail = document.createElement('span');
    detail.className = 'sr-only';
    detail.textContent = ` by ${editor}`;
    marker.append(detail);
  }
}

function receiveEdit(version, creationCursor = cursor) {
  if (!version || retracted.has(version.id)) return;
  messageSearch.invalidate(version.id, editVersion(version)); timelineFilter.invalidate(version.id, editVersion(version));
  const message = messageData.get(version.id);
  if (!message) { if (currentEdits.observe(version, creationCursor)) favorites.updateRow(version.id, version); return; }
  const fileMenu = message?.kind === 'file' && message.agent === true && version.kind === 'file' && version.agent === true;
  if (!message || (!fileMenu && (message.kind !== 'text' || version.kind !== 'text' || typeof version.text !== 'string')) ||
      editVersion(version) <= editVersion(message)) return;
  // Keep the row's object identity: its actions and profile decoration still
  // refer to it. Only the mutable text and edit metadata change.
  FerryLinkPreview.forget(message.id);
  Object.assign(message, {...(!fileMenu && {text:version.text, dismissed_previews:version.dismissed_previews}), reply_markup:version.reply_markup, edit_sequence: editVersion(version), edited_by: version.edited_by || '', edited_by_display_name: version.edited_by_display_name || ''});
  const article = rendered.get(message.id)?.article;
  if (article && !fileMenu) paintEditedText(article, message);
  const row = rendered.get(message.id); if (row) interactions.markup(row);
  refreshReplyQuotes(message); replyQuote.sourceChanged(message.id, false);
  favorites.updateRow(message.id, message);
  if (editor?.message === message) {
    for (const url of message.dismissed_previews || []) editor.dismissed.delete(url);
    renderEditPreviews(editor); refreshEditor();
  }
}

function editScrollPlace() {
  if (activeView !== 'timeline') return null;
  const anchor = Array.from(messagesElement.children).find(row => row.getBoundingClientRect().bottom > 0);
  return {follow: followsNewest(), anchor, top: anchor?.getBoundingClientRect().top};
}

function restoreEditPlace(place, changed) {
  if (!changed || !place || activeView !== 'timeline') return;
  if (place.follow) showNewest();
  else if (place.anchor?.isConnected) window.scrollBy(0, place.anchor.getBoundingClientRect().top - place.top);
}

async function openResultAction(row, action) {
  if (!actionRowIsCurrent(row) || selectingMessages || editor || forwarding.opened || sendProgress || sendingText || voice.busy) return;
  const visit = confirmationVisit, generation = authGeneration, message = row.message;
  const admitted = () => visit === confirmationVisit && generation === authGeneration && !document.hidden &&
    !selectingMessages && !editor && actionRowIsCurrent(row) && row.message === message;
  try {
    await FerryTransfer.bounded(authController.signal, signal =>
      openTimelineOriginal(message.id, message.sequence, signal, admitted, editVersion(message)));
    if (generation !== authGeneration || !chatVisible() || selectingMessages || editor) return;
    const original = rendered.get(message.id);
    if (!original || !actionRowIsCurrent(original)) return;
    if (action === 'edit') openEditor(original.message, original.article);
    else replyQuote.choose(original);
  } catch (error) {
    if (admitted() && error.name !== 'AbortError') setRecallResult('Could not open message: ' + error.message, true);
  }
}
function resultReplyAction(row) {
  const c = {...replyContext(), active:messageViewVisible()};
  if (!actionRowIsCurrent(row) || !supportsReplies || !interactions.quoteAvailable(c)) return null;
  const button = actionButton('Reply', ['M10 5L4 11l6 6', 'M4 11h10a6 6 0 0 1 6 6v2']);
  button.addEventListener('click', () => void openResultAction(row, 'reply'));
  return button;
}

function editControl(row) {
  const button = actionButton('Edit', ACTION_ICON_PATHS.edit);
  button.classList.add('edit-action');
  button.hidden = !supportsEdit;
  button.addEventListener('click', () => {
    if (!actionRowIsCurrent(row) || selectingMessages) return;
    if (row.article.classList.contains('message-result')) void openResultAction(row, 'edit');
    else openEditor(row.message, row.article);
  });
  return button;
}

function renderEditPreviews(e) {
  const host = e.form.querySelector('.edit-previews');
  host.replaceChildren();
  if (!supportsPreviewDismissal || !serverLinkPreviews) return;
  const dismissed = dismissedPreviewIdentities({dismissed_previews:[...(e.message.dismissed_previews || []), ...e.dismissed]});
  const draftLinks = messageMarkdownPreviewLinks(e.input.value);
  const postedLinks = new Set((e.input.value === e.message.text ? draftLinks : messageMarkdownPreviewLinks(e.message.text)).map(link => link.href));
  const links = draftLinks.filter(link => link.previewable && (!link.id || preferences['auto-youtube-thumbnails']) && !dismissed.has(previewIdentity(link)));
  const shown = new Set();
  for (const link of [...links.filter(l => l.provider), ...links.filter(l => !l.provider)]) {
    if (shown.has(previewIdentity(link))) continue;
    shown.add(previewIdentity(link)); if (shown.size > MAX_LINK_CARDS) break;
    const row = document.createElement('div'); row.className = 'edit-preview';
    const anchor = webAnchor(link.href); row.append(anchor);
    // Only a posted, visibly linkable URL can be fetched before Save; a new URL still
    // has its removal control but never authorizes a premature server fetch.
    if (postedLinks.has(link.href)) {
      row.append(FerryLinkPreview.forLink(anchor, link, e.message, async (url, signal) => {
        const response = await authenticatedFetch('/api/v1/messages/' + e.message.id + '/link-preview', {
          method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify({url}), signal, cache:'no-store',
        });
        signal.throwIfAborted();
        if (response.status === 401) showAccess('This device is no longer connected.');
        return response;
      }));
    }
    const remove = document.createElement('button'); remove.type = 'button'; remove.className = 'edit-preview-remove';
    remove.textContent = '×'; remove.title = 'Remove preview'; remove.setAttribute('aria-label', 'Remove preview for ' + link.href);
    remove.disabled = !!e.request;
    remove.addEventListener('click', () => {
      if (editor !== e || e.request || e.deleted) return;
      e.dismissed.add(link.href); e.note = 'Preview removed from this edit. Choose Save to apply.';
      renderEditPreviews(e); refreshEditor();
      e.input.focus({preventScroll:true});
    });
    row.append(remove); host.append(row);
  }
}

function openEditor(message, article, returnFocus = null) {
  if (!localGate.open || document.hidden || activeView !== 'timeline' || editor || !currentDevice || !supportsEdit || selectingMessages || messageData.get(message.id) !== message) return;
  const form = document.querySelector('#message-editor-template').content.firstElementChild.cloneNode(true);
  const input = form.querySelector('textarea');
  const e = editor = {message, article, form, input, base: editVersion(message), generation: authGeneration,
    returnFocus, request: null, conflict: false, deleted: false, dismissed: new Set(), note: '', save: form.querySelector('.edit-save'), cancel: form.querySelector('.edit-cancel'),
    rebase: form.querySelector('.edit-rebase'), status: form.querySelector('.edit-status'), latest: form.querySelector('.edit-latest')};
  input.value = message.text;
  e.cancel.addEventListener('click', () => { if (editor === e && !e.request) closeEditor(true); });
  form.addEventListener('keydown', event => {
    if (event.isComposing || event.keyCode === 229 || event.repeat || editor !== e) return;
    if (event.key === 'Escape' && !e.request) { event.preventDefault(); closeEditor(true); }
    if (event.key === 'Enter' && (event.ctrlKey || event.metaKey) && !event.altKey && !event.shiftKey) {
      event.preventDefault();
      if (!e.save.disabled && !e.request) form.requestSubmit(e.save);
    }
  });
  e.rebase.addEventListener('click', () => {
    if (editor !== e || e.request || e.deleted || editVersion(message) <= e.base) return;
    // Review is a separate action. It preserves the draft and never publishes;
    // Save must still compare against the exact version acknowledged here.
    e.base = editVersion(message);
    e.conflict = false;
    e.note = 'Your draft is unchanged. Choose Save to publish it against this version.';
    refreshEditor();
    input.focus({preventScroll: true});
  });
  input.addEventListener('input', () => { e.note = ''; renderEditPreviews(e); refreshEditor(); });
  form.addEventListener('submit', event => { event.preventDefault(); void saveEdit(e); });
  article.append(form);
  renderEditPreviews(e);
  if (supportsTextHistory) e.history = createMessageEditHistory({
    host:form.querySelector('.edit-history-host'), message, request:authenticatedFetch,
    current:() => editor === e && !e.deleted && localGate.open && e.generation === authGeneration,
    lostSession:() => showAccess('This device is no longer connected.'),
    restore(text) {
      if (editor !== e || e.request || e.deleted) return;
      input.value = text; e.note = 'Historical text restored to your draft. Choose Save to publish.';
      refreshEditor(); input.focus({preventScroll:true});
    },
  });
  messagesElement.classList.add('is-editing');
  renderRecallToolbar();
  refreshEditor();
  input.focus({preventScroll: true});
}

function refreshEditor() {
  const e = editor;
  if (!e || e.deleted) return;
  const newer = editVersion(e.message) > e.base;
  const busy = Boolean(e.request);
  const tooLarge = new TextEncoder().encode(e.input.value).byteLength > 65536;
  e.input.readOnly = busy;
  for (const button of e.form.querySelectorAll('.edit-preview-remove')) button.disabled = busy;
  e.history?.sync(busy);
  e.cancel.disabled = busy;
  e.save.disabled = busy || !supportsEdit || newer || e.conflict || tooLarge || !e.input.value.trim() || e.input.value === e.message.text && !e.dismissed.size;
  e.rebase.hidden = !supportsEdit || !newer || busy;
  e.latest.hidden = !newer || busy;
  const posted = e.latest.querySelector('p');
  if (newer && posted.textContent !== e.message.text) posted.textContent = e.message.text;
  e.status.textContent = busy ? 'Saving…' : !supportsEdit ? 'This server does not support editing.' :
    newer ? 'The posted text changed. Review the latest version before saving your draft.' :
    e.conflict ? 'The posted text changed. Waiting for the latest version; your draft is unchanged.' :
    tooLarge ? 'Text is limited to 64 KiB. Shorten this edit before saving.' : e.note;
}

function closeEditor(restoreFocus = false) {
  const e = editor;
  if (!e) return;
  editor = null;
  e.request?.abort(); e.history?.dispose();
  const hadFocus = e.form.contains(document.activeElement) || document.activeElement === document.body;
  e.form.remove();
  messagesElement.classList.remove('is-editing');
  welcome.hidden = rendered.size !== 0;
  renderRecallToolbar();
  if (restoreFocus && hadFocus && activeView === 'timeline') {
    (e.returnFocus?.isConnected ? e.returnFocus :
      e.article.querySelector('.edit-action')?.isConnected ? e.article.querySelector('.edit-action') : textInput).focus({preventScroll: true});
  }
}

function recoverDeletedEdit(id) {
  const e = editor;
  if (!e || e.deleted || e.message.id !== id) return;
  const hadFocus = e.form.contains(document.activeElement);
  e.deleted = true; e.history?.sync(true); e.history?.dispose();
  e.request?.abort(); e.request = null;
  e.input.readOnly = true;
  e.save.hidden = e.rebase.hidden = e.latest.hidden = true;
  e.cancel.disabled = false; e.cancel.textContent = 'Close';
  e.status.textContent = 'This message was deleted. Copy your draft before closing it.';
  const copy = document.createElement('button');
  copy.type = 'button'; copy.className = 'secondary'; copy.textContent = 'Copy draft';
  copy.addEventListener('click', () => {
    if (copyToClipboard(e.input.value)) copy.textContent = 'Copied';
    else { e.input.focus(); e.input.select(); copy.textContent = 'Text selected; use your copy shortcut'; }
  });
  e.cancel.before(copy);
  e.form.classList.add('edit-recovery');
  // Keep both drafts: recovering an edited row must never replace a different
  // unsent composer draft or queue a file without the user's choice.
  messagesElement.before(e.form);
  if (hadFocus) e.input.focus({preventScroll: true});
}

async function saveEdit(e) {
  const {message} = e;
  // Not tied to visibility: a response that lands while the tab is hidden must still finish the save.
  const current = () => e === editor && !e.deleted && localGate.open && e.generation === authGeneration && messageData.get(message.id) === message;
  if (!current() || e.request || !supportsEdit || e.conflict || editVersion(message) !== e.base ||
      !e.input.value.trim() || e.input.value === message.text && !e.dismissed.size || new TextEncoder().encode(e.input.value).byteLength > 65536) return;
  e.request = new AbortController();
  const request = e.request;
  const timer = setTimeout(() => request.abort(), 30000);
  refreshEditor();
  try {
    const response = await authenticatedFetch(`/api/v1/messages/${message.id}/text`, {
      method: 'PUT', headers: {'Content-Type': 'application/json'}, signal: request.signal,
      body: JSON.stringify({text: e.input.value, expected_edit_sequence: e.base, ...(supportsPreviewDismissal && e.dismissed.size ? {dismissed_previews:[...e.dismissed]} : {})}),
    });
    if (!current()) return;
    if (response.status === 401) { connectionLost(); return; }
    if (!response.ok) {
      const error = await responseError(response);
      if (!current()) return;
      if (response.status === 409 && error.code === 'edit_conflict') {
        e.conflict = true;
        void loadMessages();
        return;
      }
      // An older server can return 404 for the route itself. Only the feed's
      // retraction stream confirms deletion; keep the draft on any other error.
      throw error;
    }
    const saved = await response.json();
    if (!current()) return;
    if (saved.id !== message.id || saved.kind !== 'text' || typeof saved.text !== 'string' || editVersion(saved) <= e.base) {
      throw new Error('The server did not confirm a new version');
    }
    if (e.dismissed.size && [...e.dismissed].some(url => !saved.dismissed_previews?.includes(url))) {
      throw new Error('The server did not confirm preview removal. Update the server and try again.');
    }
    const place = editScrollPlace();
    receiveEdit(saved);
    // A poll can already hold a newer version than this successful response.
    // Do not overwrite it or dismiss the user's draft in that case.
    if (editVersion(message) === editVersion(saved)) closeEditor(true);
    restoreEditPlace(place, true);
  } catch (error) {
    if (current()) e.note = `Could not confirm the edit: ${error.name === 'AbortError' ? 'request interrupted; check the posted text before trying again.' : error.message}`;
  } finally {
    clearTimeout(timer);
    if (e === editor) { e.request = null; refreshEditor(); }
  }
}

async function recallMessage(id, signal = authController.signal) {
  const generation = authGeneration;
  const response = await authenticatedFetch(`/api/v1/messages/${id}`, { method: "DELETE", signal });
  if (generation !== authGeneration) return;
  if (response.status === 401) { connectionLost(); return; }
  if (!response.ok) throw new Error(await readError(response));
  removeMessage(id);
}

function retractControl(row) {
  const {message} = row;
  const button = actionButton("Delete", ACTION_ICON_PATHS.recall);
  button.addEventListener("click", async () => {
    const visit = confirmationVisit, generation = authGeneration;
    const isCurrent = () => confirmationIsCurrent(visit, generation) &&
      button.isConnected && !button.disabled && !selectingMessages &&
      actionRowIsCurrent(row);
    if (!isCurrent() || await requestConfirmation({
      title: "Delete message?",
      message: "Delete this message from all devices? Copies and downloads already saved will remain.",
      action: "Delete message", returnFocus: button.closest("article.message"), isCurrent,
    }) !== true || !isCurrent()) return;
    button.disabled = true;
    setRecallResult();
    setActionLabel(button, "Deleting…");
    renderRecallToolbar();
    try {
      await recallMessage(message.id);
      if (generation !== authGeneration) return;
      sendError = "";
      renderStatus();
    } catch (error) {
      if (generation !== authGeneration || error.name === "AbortError") return;
      if (confirmationVisit === visit) setRecallResult(`Could not delete message: ${error.message}`, true);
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
  syncSelectionFeedback();
}

function activeMessageContainer() {
  if (activeView === 'favorites') return document.querySelector('#favorites-results');
  if (activeView === 'search') return document.querySelector('#search-results');
  if (activeView === 'timeline') return timelineFilter.active ? document.querySelector('#timeline-filter-results') : messagesElement;
  return null;
}
function activeMessageRows() {
  const list = activeMessageContainer();
  return list === messagesElement ? rendered : resultLists.get(list)?.rows || new Map();
}
function messageViewVisible() {
  const list = activeMessageContainer();
  return !!list && !list.closest('[hidden]') && currentDevice && timelines.ready;
}
function actionRowIsCurrent(row) {
  return !!row && messageViewVisible() && activeMessageRows().get(row.message.id) === row &&
    !retracted.has(row.message.id) && logicalArticleLocation(row.article)?.isConnected;
}
function selectedMessageRows() {
  return [...activeMessageRows().values()].filter(row => row.article.querySelector('.recall-choice')?.checked)
    .sort((a, b) => a.message.sequence - b.message.sequence);
}
function checkedMessages() {
  return selectedMessageRows().map(row => row.article.querySelector('.recall-choice'));
}
function registerResultList(element, result) {
  resultLists.set(element, result);
  bindMessageSelection(element);
}
function retireResultContext(element) {
  if (activeMessageContainer() !== element) return;
  invalidateConfirmation();
  resetMessageSelection();
}
function focusMessageView() {
  const target = selectingMessages ? cancelSelectionButton : !chatMenu.button.hidden ? chatMenu.button :
    activeView === 'favorites' ? document.querySelector('#favorites-back') : activeView === 'search' ? document.querySelector('#search-query') :
    timelineFilter.active ? typeFilterButton : textInput;
  if (!target.closest('[hidden]')) target.focus({preventScroll:true});
}
function resultRowsChanged(element) {
  if (pendingResultUpdates.has(element)) return;
  pendingResultUpdates.add(element);
  // Coalesce pages and tag ACKs: every row is reconciled before the toolbar
  // inspects the selection. A self-removing ACK must finish in its own scope.
  queueMicrotask(() => {
    pendingResultUpdates.delete(element);
    if (activeMessageContainer() !== element) return;
    renderRecallToolbar();
    if (document.activeElement === document.body && selectingMessages) cancelSelectionButton.focus({preventScroll:true});
  });
}
function syncSelectionFeedback() {
  const results = messageViewVisible() && activeMessageContainer() !== messagesElement;
  const list = activeMessageContainer();
  if (results) {
    if (selectionFeedback.nextElementSibling !== list) list.before(selectionFeedback);
  } else if (selectionFeedback.parentElement !== composerShell) composerShell.prepend(selectionFeedback);
  selectionFeedback.classList.toggle('result-feedback', !!results);
  if (selectingMessages || results) {
    if (recallResult.parentElement !== selectionFeedback) selectionFeedback.append(recallResult);
  } else if (recallResult.parentElement !== recallToolbar) favoritesButton.before(recallResult);
  selectionFeedback.hidden = !(selectingMessages || results) || !recallResult.textContent;
}

function renderRecallToolbar() {
  if (selectingMessages && chatVisible()) timelineVirtualizer.mutate(() => {});
  timelineVirtualizer.refresh();
  const list = activeMessageContainer(), rows = activeMessageRows(), visible = messageViewVisible();
  const page = activeView === 'favorites' ? favoritesPage : activeView === 'search' ? searchPage : null;
  const pageBar = page?.querySelector('.page-bar');
  recallToolbar.classList.toggle('result-toolbar', !!pageBar);
  if (pageBar) {
    if (recallToolbar.parentElement !== pageBar) pageBar.append(recallToolbar);
  } else if (recallToolbar.parentElement !== conversationElement) {
    document.querySelector('#timeline-filter-panel').before(recallToolbar);
  }
  for (const resultPage of [favoritesPage, searchPage]) resultPage.querySelector('.back-to-chat').hidden =
    resultPage === page && selectingMessages;
  recallToolbar.setAttribute('aria-label', pageBar ? (activeView === 'favorites' ? 'Favorites actions' : 'Search actions') : 'Timeline controls');
  recallToolbar.querySelector('.timeline-filters').hidden = activeView !== 'timeline';
  syncSelectionFeedback();
  updateComposer();
  recallToolbar.classList.toggle('is-selecting', selectingMessages);
  batches.syncSelection();
  messagesElement.classList.toggle('is-selecting', selectingMessages && list === messagesElement);
  for (const [element, result] of resultLists) {
    element.classList.toggle('is-selecting', selectingMessages && element === list);
    element.classList.toggle('supports-favorites', favorites.supported);
    element.classList.toggle('supports-tags', messageTags.shown);
    result.layout.syncSelection();
  }
  favoritesButton.hidden = !chatVisible() || selectingMessages || !favorites.shown;
  searchButton.hidden = !chatVisible() || selectingMessages;
  recallToolbar.hidden = !visible;
  document.getElementById('clear-history').hidden = !timelines.managed || selectingMessages || !chatVisible();
  for (const row of rows.values()) {
    const forward = row.article.querySelector('.forward-action');
    if (forward) forward.hidden = !forwarding.available(row.message);
  }
  selectMessagesButton.hidden = !visible || selectingMessages || !rows.size;
  selectMessagesButton.disabled = Boolean(editor) || Boolean(list?.querySelector('.message-action:disabled'));
  selectionCount.hidden = cancelSelectionButton.hidden = recallSelectedButton.hidden = !selectingMessages;
  autoCleanup.sync(chatVisible() && timelines.managed && !selectingMessages, selectingMessages);
  notifications.syncMenu();
  chatMenu.sync();
  selectionActions.sync();
  if (!selectingMessages) return;
  for (const {article} of rows.values()) article.querySelector('.recall-choice').disabled = recallingSelection || selectionActions.busy || forwarding.opened;
  const count = checkedMessages().length;
  selectionCount.textContent = count + ' selected';
  const stopping = recallingSelection && recallAttempt.stopping || selectionActions.stopping;
  cancelSelectionButton.disabled = stopping || selectionActions.busy && !selectionActions.stoppable || forwarding.opened;
  cancelSelectionButton.textContent = stopping ? 'Stopping…' : recallingSelection || selectionActions.stoppable ? 'Stop' : selectionActions.busy ? 'Updating…' : 'Cancel';
  recallSelectedButton.disabled = recallingSelection || selectionActions.busy || forwarding.opened || !count;
  recallSelectedButton.textContent = recallingSelection ? 'Deleting…' : recallAttempt ? 'Retry' : 'Delete';
}

function resetMessageSelection() {
  selectionActions.reset();
  selectingMessages = false;
  recallingSelection = false;
  recallAttempt = null;
  for (const choice of document.querySelectorAll('.recall-choice:checked, .recall-choice:disabled')) {
    choice.checked = choice.disabled = false;
  }
  for (const failure of document.querySelectorAll('.recall-failure')) failure.remove();
  setRecallResult();
  renderRecallToolbar();
}

function beginMessageSelection(rows = []) {
  if (!messageViewVisible() || document.hidden || selectingMessages || editor || recallingSelection || selectionActions.busy || forwarding.opened ||
      rows.some(row => !actionRowIsCurrent(row))) return;
  contextActions.close();
  for (const {layout} of resultLists.values()) layout.context.close();
  selectingMessages = true;
  for (const row of rows) row.article.querySelector('.recall-choice').checked = true;
  setRecallResult();
  renderRecallToolbar();
  cancelSelectionButton.focus({preventScroll:true});
}
selectMessagesButton.addEventListener('click', () => {
  if (!selectMessagesButton.disabled && !selectMessagesButton.hidden) beginMessageSelection();
});
function cancelMessageSelection() {
  if (selectionActions.busy) { selectionActions.stop(); return; }
  if (forwarding.opened) return;
  if (recallingSelection) {
    // The DELETE in flight may have committed; let it resolve and stop before the next one.
    recallAttempt.stopping = true;
    setRecallResult("Stopping after the current request.");
    renderRecallToolbar();
    return;
  }
  resetMessageSelection();
  focusMessageView();
}
cancelSelectionButton.addEventListener("click", cancelMessageSelection);
// Escape leaves selection like Cancel, but not from the composer and not
// while a confirmed batch is running. Rows are not focusable, so a click on
// one leaves focus on the page body.
document.addEventListener("keydown", (event) => {
  if (event.key !== "Escape" || event.defaultPrevented || !selectingMessages || recallingSelection || selectionActions.busy) return;
  if (event.target !== document.body && !activeMessageContainer()?.contains(event.target) && !recallToolbar.contains(event.target)) return;
  if (composerShell.contains(event.target) || !attachmentMenu.hidden || document.querySelector("dialog[open]")) return;
  event.preventDefault();
  cancelMessageSelection();
});

// In selection mode a click anywhere on the row chooses it, even on a file
// card or image. Native checkbox activation (including Space) stays native.
function bindMessageSelection(list) {
  list.addEventListener('click', event => {
    const article = event.target.closest('article.message');
    if (!selectingMessages || activeMessageContainer() !== list || !article || event.target.matches('.recall-choice')) return;
    event.preventDefault();
    event.stopPropagation();
    article.querySelector('.recall-choice').click();
  }, true);
  list.addEventListener('change', event => {
    if (!event.target.matches('.recall-choice') || activeMessageContainer() !== list) return;
    selectionChanged(event.target.closest('.message'));
  });
}
bindMessageSelection(messagesElement);

function selectionChanged(row) {
  row.querySelector(".recall-failure")?.remove();
  row.querySelector(".selection-failure")?.remove();
  recallAttempt = null;
  setRecallResult();
  renderRecallToolbar();
}

recallSelectedButton.addEventListener('click', async () => {
  if (!selectingMessages || recallingSelection || selectionActions.busy || forwarding.opened) return;
  const rows = selectedMessageRows();
  if (!rows.length) return;
  const visit = confirmationVisit, generation = authGeneration, list = activeMessageContainer(), chat = list === messagesElement;
  // A chat batch outlives a view change (message-recall.md: opening Devices keeps a running batch);
  // a result batch belongs to its result view and ends with it.
  const liveVisit = () => generation === authGeneration && localGate.open && !authController.signal.aborted && selectingMessages &&
    (chat || visit === confirmationVisit && activeMessageContainer() === list);
  const listed = row => chat ? rendered.get(row.message.id) === row && !retracted.has(row.message.id) : actionRowIsCurrent(row);
  const isCurrent = () => confirmationIsCurrent(visit, generation) && liveVisit() && !recallingSelection && !selectionActions.busy && !forwarding.opened &&
    selectedMessageRows().length === rows.length && rows.every(row => actionRowIsCurrent(row) && row.article.querySelector('.recall-choice').checked);
  const scope = rows.length + ' selected ' + (rows.length === 1 ? 'message' : 'messages');
  if (!isCurrent() || await requestConfirmation({
    title: 'Delete selected messages?',
    message: 'Delete ' + scope + ' from all devices? Copies, downloads and backups outside Ferry will remain.',
    action: 'Delete selected', returnFocus: recallSelectedButton, isCurrent,
  }) !== true || !isCurrent()) return;
  const attempt = recallAttempt = {stopping:false, list};
  recallingSelection = true;
  const requested = new Set();
  let confirmed = 0;
  for (const failure of list.querySelectorAll('.recall-failure')) failure.remove();
  setRecallResult();
  renderRecallToolbar();
  for (const row of rows) {
    if (!liveVisit() || recallAttempt !== attempt) return;
    if (attempt.stopping || document.hidden) break;
    if (!listed(row)) continue;
    const id = row.message.id;
    requested.add(id);
    try {
      await recallMessage(id);
      if (generation !== authGeneration) return;
      confirmed++;
    } catch (error) {
      if (!liveVisit() || recallAttempt !== attempt) return;
      if (listed(row)) {
        const failure = row.article.querySelector('.recall-failure') || document.createElement('span');
        failure.className = 'recall-failure'; failure.setAttribute('role', 'status');
        failure.textContent = 'Delete failed: ' + error.message;
        row.body.after(failure);
      }
    }
  }
  if (!liveVisit() || recallAttempt !== attempt) return;
  const remaining = rows.filter(listed);
  const failed = remaining.filter(row => requested.has(row.message.id)).length;
  const unsent = remaining.length - failed;
  recallingSelection = false;
  if (!remaining.length && list === messagesElement) resetMessageSelection();
  else if (!remaining.length) recallAttempt = null;
  // A peer's confirmed retraction is also a known deletion. Merely leaving
  // a result filter is not: keep that outcome separate from successful DELETEs.
  const deleted = Math.max(confirmed, rows.filter(row => retracted.has(row.message.id)).length);
  const removed = rows.length - deleted - remaining.length;
  setRecallResult('Deleted ' + deleted + ' of ' + rows.length + '.' +
    (failed ? ' ' + failed + ' failed.' : '') + (unsent ? ' ' + unsent + ' not sent.' : '') +
    (removed > 0 ? ' ' + removed + ' no longer in this view.' : ''), failed > 0);
  renderRecallToolbar();
  if (activeMessageContainer() === list && document.activeElement === document.body) {
    const next = selectingMessages ? remaining.length ? recallSelectedButton : cancelSelectionButton : rendered.size ? chatMenu.button : textInput;
    next.focus({preventScroll:true});
  }
});

function canPreviewImage(type, size, presentation) {
  return typeof type === "string" && type.toLowerCase().startsWith("image/") &&
    Number.isSafeInteger(size) && size > 0 && size <= FerryImageLimit.previewBytes(presentation);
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
function disposeFigure(figure, retireGallery = true) {
  coveredFigures.delete(figure);
  pendingImages.delete(figure);
  imageObserver.unobserve(figure);
  imageRequests.get(figure)?.abort();
  if (retireGallery) imageGallery?.removed(figure.closest('.message-body'));
  const url = messageImages.get(figure);
  if (url) {
    URL.revokeObjectURL(url);
    messageImages.delete(figure);
  }
}

// A rendered message owns its thumbnail until that message is detached.
// Disk-budget eviction must never revoke an object URL still used by the UI.
function retireDetachedFigure(figure) {
  if (figure.isConnected) return;
  const article = figure.closest('article.message');
  const retained = article && rendered.get(article.dataset.messageId)?.article === article;
  disposeFigure(figure,!retained);
}
function trimMessageImages() {
  for (const figure of messageImages.keys()) retireDetachedFigure(figure);
}
// Result lists also own transient URLs. Reparenting a batch is not removal;
// inspect final connectedness after the mutation completes, and distinguish a
// suspended timeline article from a result that actually left its view.
const removedImageViews = new MutationObserver(records => {
  for (const record of records) for (const node of record.removedNodes) {
    if (!(node instanceof Element)) continue;
    if (node.matches('.message-image')) retireDetachedFigure(node);
    for (const figure of node.querySelectorAll('.message-image')) retireDetachedFigure(figure);
  }
});
for (const list of [messagesElement, document.querySelector('#search-results'),
  document.querySelector('#favorites-results'), document.querySelector('#timeline-filter-results')]) {
  if (list) removedImageViews.observe(list,{childList:true,subtree:true});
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
  const eligible = canPreviewImage(message.file.media_type, message.file.size, message.file.presentation);
  if (eligible) galleryFiles.set(body, message);
  else galleryFiles.delete(body);
  if (eligible && preferences.images === 'auto') return preview(false);
  const kind = FerryMedia.kind(message.file);
  body.append(fileCard(message, kind));
  // Without inline players (a preference), audio and video stay a file card that downloads.
  if (kind && preferences['show-media-players'] !== false) body.append(FerryMedia.player(message, kind));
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
  figure.querySelector('.preview-image')?.remove();
  figure.classList.remove('is-deferred'); figure.classList.add('is-loading');
  figure.setAttribute('aria-busy', 'true');
  const abortRequest = () => request.abort();
  authSignal.addEventListener("abort", abortRequest, { once: true });
  // A request to a laptop that went to sleep or a dropped Wi-Fi link can hang
  // with no error at all; give up and offer the file card instead.
  let timedOut = false, timer;
  try {
    await queueImagePreview(request.signal, async () => {
      timer = setTimeout(() => {
        timedOut = true;
        request.abort();
      }, IMAGE_LOAD_TIMEOUT_MS);
      if (generation !== authGeneration || !figure.isConnected || !pendingImages.has(figure)) return;
      if (document.hidden || imageGallery || figure.closest('[hidden], details:not([open])')) return retryMessageImage(figure);
      trimMessageImages();
      const blob = await readMessageThumbnail(message, request.signal);
      request.signal.throwIfAborted();
      if (generation !== authGeneration || retracted.has(message.id) || !figure.isConnected || !pendingImages.has(figure)) return;
      const objectURL = URL.createObjectURL(blob);
      messageImages.set(figure, objectURL);
      const image = figure.querySelector("img");
      image.tabIndex = 0;
      image.setAttribute('role', 'button');
      image.setAttribute('aria-label', `View or save ${message.file.name}`);
      image.onkeydown = event => {
        if (!selectingMessages && (event.key === 'Enter' || event.key === ' ')) { event.preventDefault(); image.click(); }
      };
      image.setAttribute('aria-haspopup', 'dialog');
      image.onclick = () => openMessageGallery(image);
      image.src = objectURL;
      await decodeImagePreview(image, request.signal);
      request.signal.throwIfAborted();
      if (generation !== authGeneration || !figure.isConnected || !pendingImages.has(figure)) return;
      imagePreviewPixels(image); // Throws past the decoded-pixel bound.
      trimMessageImages();
      image.hidden = false;
      figure.style.removeProperty('width'); figure.style.removeProperty('aspect-ratio');
      figure.classList.remove("is-loading"); figure.removeAttribute("aria-busy");
    });
  } catch (error) {
    if (imagePreviewCache.retired(message.id)) return fallBackToFileCard(figure, message);
    // A reconnect aborts every request in flight; the image loads again once
    // it is on screen under the new connection.
    if (!timedOut && (generation !== authGeneration || request.signal.aborted || error.name === "AbortError")) {
      const url = messageImages.get(figure);
      if (url) { figure.querySelector('img')?.removeAttribute('src'); URL.revokeObjectURL(url); messageImages.delete(figure); }
      return retryMessageImage(figure);
    }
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
  const body = figure.closest('.message-body');
  figure.replaceWith(fileCard(message));
  if (body && canPreviewImage(message.file.media_type, message.file.size, message.file.presentation)) {
    const open = document.createElement('button');
    open.type = 'button'; open.className = 'secondary preview-image'; open.textContent = 'Open image';
    open.title = 'Thumbnail unavailable. Open the full image.';
    open.addEventListener('click', () => openMessageGallery(open));
    body.append(open);
  }
}

async function readMessageThumbnail(message, signal) {
  messageFilePath(message);
  if (!canPreviewImage(message.file.media_type, message.file.size, message.file.presentation)) throw new Error('Not an eligible image.');
  return imagePreviewCache.read(message, signal);
}

// Full-size bytes are requested only by an explicit open of this image.
async function readImagePreview(message, signal) {
  const {size, media_type, presentation} = message.file;
  if (!canPreviewImage(media_type, size, presentation)) throw new Error('Not an eligible image.');
  // Other formats remain exact original reads. HEIC/HEIF need the Server's
  // browser-readable rendering; downloading still uses the original route.
  const rendering = ['image/heic', 'image/heif'].includes(media_type.toLowerCase());
  const response = await authenticatedFetch(messageFilePath(message) + (rendering ? '/preview' : ''), {cache: 'no-store', signal});
  signal.throwIfAborted();
  if (response.status === 401) connectionLost();
  const responseType = response.headers.get('Content-Type')?.split(';')[0].trim().toLowerCase();
  if (response.status !== 200 || !responseType?.startsWith('image/') || rendering && responseType !== 'image/jpeg') {
    await response.body?.cancel();
    throw new Error(response.status === 200 ? 'Not an image response.' : `Request failed (${response.status}).`);
  }
  const blob = await boundedPreviewBlob(response, rendering ? FerryImageLimit.previewBytes(presentation) : size);
  signal.throwIfAborted();
  if (!rendering && blob.size !== size) throw new Error('Incomplete image file.');
  // PNG/JPEG headers expose dimensions before decode; other supported formats
  // are checked again after the browser decodes them in the same serial slot.
  const header = rasterHeader(new Uint8Array(await blob.slice(0, 65536).arrayBuffer()));
  signal.throwIfAborted();
  if (header) imagePreviewPixels(header);
  return blob;
}

function openMessageGallery(trigger) {
  const root = trigger.closest('#messages, #search-results, #favorites-results, #timeline-filter-results');
  if (!root || document.hidden || !currentDevice || !localGate.open || !trigger.isConnected || trigger.closest('[hidden], details:not([open])') || document.querySelector('.viewer')) return;
  // Result bodies are mounted only after their view admits the original. Never
  // resolve a result through the timeline or expand it through its batch ID.
  const entries = [];
  const articles = root === messagesElement ? timelineVirtualizer.articles() : root.querySelectorAll('article.message');
  for (const article of articles) {
    const body = article.querySelector(':scope > .message-body'), message = galleryFiles.get(body);
    const location = root === messagesElement ? timelineVirtualizer.location(article) : article;
    if (message && !retracted.has(message.id) && !location.closest('[hidden], details:not([open])')) entries.push({body, message});
  }
  const initial = entries.findIndex(({body}) => body.contains(trigger));
  if (initial < 0) return;
  // The modal covers the feed. Don't race the gallery with background figure reads.
  for (const request of imageRequests.values()) request.abort();
  imageGallery = showImageGallery({origin: root, entries, initial, trigger, automatic: preferences.images === 'auto', schedule:queueImagePreview,
    cached: ({body}) => messageImages.get(body.querySelector('.message-image')),
    download: downloadMessageFile,
    async thumbnail(message, controller) { return readMessageThumbnail(message, controller.signal); },
    async read(message, controller) {
      const timer = setTimeout(() => controller.abort(new DOMException('Image request timed out.', 'TimeoutError')), IMAGE_LOAD_TIMEOUT_MS);
      try { return await readImagePreview(message, controller.signal); }
      finally { clearTimeout(timer); }
    },
    onClose() {
      imageGallery = null;
      timelineVirtualizer.refresh();
      resumeUncoveredFigures(); syncLinkPreviews();
    },
  });
  syncLinkPreviews();
}

// Shared profile inspection only. It never joins a message gallery or changes its original.
function openProfileViewer(source, name, trigger) {
  if (!localGate.open || !trigger.isConnected || trigger.closest('[hidden]') || document.querySelector('.viewer')) return;
  const overlay = document.createElement('dialog');
  overlay.className = 'viewer image-gallery profile-viewer';
  overlay.setAttribute('aria-label', name);
  const header = document.createElement('header'), caption = document.createElement('span');
  header.className = 'gallery-header'; caption.className = 'gallery-caption'; caption.textContent = name;
  const close = document.createElement('button');
  close.className = 'gallery-control gallery-close'; close.type = 'button'; close.textContent = 'Close'; close.autofocus = true;
  close.setAttribute('aria-label', 'Close profile photo');
  header.append(caption, close);
  const stage = document.createElement('div'), image = document.createElement('img');
  stage.className = 'gallery-stage'; image.className = 'gallery-image';
  image.src = source; image.alt = name; stage.append(image); overlay.append(header, stage);
  const zoom = createImageZoom(stage, image);
  let closed = false;
  const dismiss = () => {
    if (closed) return;
    closed = true; zoom.dispose(); image.removeAttribute('src');
    overlay.close(); overlay.remove(); syncLinkPreviews();
    if (localGate.open && trigger.isConnected && !trigger.closest('[hidden]')) trigger.focus({preventScroll: true});
  };
  close.addEventListener('click', dismiss);
  overlay.addEventListener('click', event => {
    if (event.target === overlay || event.target === stage || event.target === image) dismiss();
  });
  overlay.addEventListener('cancel', event => { event.preventDefault(); dismiss(); });
  document.querySelector('#app-shell').append(overlay);
  overlay.showModal(); syncLinkPreviews();
  return {close:dismiss};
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

// The menu closes before a copy finishes, so its result also goes to the status line.
function copyFeedback(button, idleLabel) {
  const show = (label, paths, report = "") => {
    button.replaceChildren(createIcon(paths, "action-icon"));
    setActionLabel(button, label);
    if (report || activityStatus === button.dataset.report) {
      activityStatus = button.dataset.report = report;
      renderStatus();
    }
  };
  return (label, paths, report) => {
    show(label, paths, report);
    clearTimeout(button.dataset.timer);
    button.dataset.timer = setTimeout(() => show(idleLabel, ACTION_ICON_PATHS.copy), 1600);
  };
}

function copyControl(row) {
  const button = actionButton("Copy", ACTION_ICON_PATHS.copy), feedback = copyFeedback(button, "Copy");
  button.addEventListener("click", () => {
    if (!actionRowIsCurrent(row) || selectingMessages) return;
    const textElement = row.body.querySelector('.message-text');
    const copied = copyToClipboard(row.message.text);
    // Clipboard fallback uses a temporary textarea. Return focus before selecting raw source.
    row.article.focus({preventScroll:true});
    if (copied) {
      feedback("Copied", ACTION_ICON_PATHS.copied, "Copied.");
    } else {
      // Leave the original text selected so the platform's copy shortcut still works.
      textElement.showSourceForSelection?.(row.message.text);
      getSelection().selectAllChildren(textElement);
      feedback("Text selected; press your copy shortcut", ACTION_ICON_PATHS.copy, "Text selected; press your copy shortcut.");
    }
  });
  return button;
}

function copyImageControl(row) {
  const button = actionButton("Copy image", ACTION_ICON_PATHS.copy), feedback = copyFeedback(button, "Copy image");
  button.addEventListener("click", () => {
    if (!actionRowIsCurrent(row) || selectingMessages) return;
    // Safari accepts only a write begun inside the click, so it gets the PNG as a promise.
    navigator.clipboard.write([new ClipboardItem({"image/png": messageImagePNG(row.message)})]).then(
      () => feedback("Copied", ACTION_ICON_PATHS.copied, "Image copied."),
      () => feedback("Copy image", ACTION_ICON_PATHS.copy, "Couldn't copy the image. Save it instead."));
  });
  return button;
}

async function messageImagePNG(message, visit = authController.signal) {
  const controller = new AbortController(), signal = AbortSignal.any([visit, controller.signal]);
  const timer = setTimeout(() => controller.abort(new DOMException('Image request timed out.', 'TimeoutError')), IMAGE_LOAD_TIMEOUT_MS);
  try {
    const blob = await queueImagePreview(signal, () => readImagePreview(message, signal));
    if (blob.type === "image/png") return blob;
    const bitmap = await createImageBitmap(blob, {imageOrientation: "from-image"});
    try {
      imagePreviewPixels(bitmap);
      const canvas = new OffscreenCanvas(bitmap.width, bitmap.height);
      canvas.getContext("2d").drawImage(bitmap, 0, 0);
      const png = await canvas.convertToBlob({type: "image/png"});
      signal.throwIfAborted();
      return png;
    } finally { bitmap.close(); }
  } finally { clearTimeout(timer); }
}

// Safari takes one clipboard item per image. Chromium and Firefox refuse more than
// one, so there the images are stacked into a single picture: one paste brings them all.
// Leaving the view or locking Ferry aborts the visit: nothing reaches the clipboard afterwards.
async function copyImages(messages, visit) {
  const controller = new AbortController(), signal = AbortSignal.any([visit, controller.signal]);
  const images = messages.map(message => messageImagePNG(message, signal));
  for (const png of images) png.catch(() => {}); // A refused write never looks at them.
  try {
    try {
      await navigator.clipboard.write(images.map(png => new ClipboardItem({"image/png": png})));
      return "";
    } catch (error) {
      if (signal.aborted || images.length === 1) throw error;
      const stacked = stackImages(images, signal);
      stacked.catch(() => {});
      await navigator.clipboard.write([new ClipboardItem({"image/png": stacked})]);
      return " as one picture";
    }
  } finally { controller.abort(); } // Ends the downloads a failed copy left.
}

const STACKED_PIXELS = 16_000_000; // Labels in three phone photos stay readable, and apps still accept the paste.
async function stackImages(images, signal) {
  const parts = [], gap = 12;
  try {
    for (const png of await Promise.all(images)) {
      signal.throwIfAborted();
      const full = await createImageBitmap(png);
      const scale = Math.min(1, Math.sqrt(STACKED_PIXELS / images.length / (full.width * full.height)));
      parts.push(scale === 1 ? full : await createImageBitmap(full, {resizeWidth: Math.max(1, Math.round(full.width * scale)),
        resizeHeight: Math.max(1, Math.round(full.height * scale)), resizeQuality: "high"}).finally(() => full.close()));
    }
    const width = Math.max(...parts.map(part => part.width));
    const height = parts.reduce((height, part) => height + part.height + gap, -gap);
    const fit = Math.min(1, Math.sqrt(STACKED_PIXELS / (width * height)), 32_767 / height); // Firefox's longest canvas side.
    const canvas = new OffscreenCanvas(Math.ceil(width * fit), Math.floor(height * fit));
    const context = canvas.getContext("2d");
    context.fillStyle = "#fff"; context.fillRect(0, 0, canvas.width, canvas.height);
    context.scale(fit, fit);
    let top = 0;
    for (const part of parts) { context.drawImage(part, (width - part.width) >> 1, top); top += part.height + gap; }
    const png = await canvas.convertToBlob({type: "image/png"});
    signal.throwIfAborted();
    return png;
  } finally { for (const part of parts) part.close(); }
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
    localGate.open && !document.hidden && trigger?.isConnected && !trigger.closest('[hidden]');
  if (!current()) return;
  const result = trigger?.closest('.message-result');
  const galleryNotice = trigger.closest('.image-gallery')?.querySelector('.gallery-notice span');
  if (galleryNotice) galleryNotice.textContent = '';
  result?.querySelector('.download-error')?.remove();
  activityStatus = "Downloading…";
  sendError = "";
  renderStatus();
  try {
    const response = await authenticatedFetch(`${messageFilePath(message)}/link`, { method: "POST", cache: "no-store", signal: authController.signal });
    if (!current()) return;
    if (response.status === 401) {
      connectionLost();
      return;
    }
    if (!response.ok) throw new Error(await readError(response));
    const link = await response.json();
    if (typeof link.url !== "string" || !/^\/api\/v1\/downloads\/[A-Za-z0-9_-]{43}$/.test(link.url)) throw new Error("Invalid download link.");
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
    } else if (galleryNotice) {
      galleryNotice.textContent = 'Could not download: ' + error.message;
    } else sendError = error.message;
  } finally {
    if (generation === authGeneration) {
      activityStatus = "";
      renderStatus();
    }
  }
}

// Use the same small end zone for following new messages and offering the arrow.
function nearChatBottom(tolerance = 48) {
  return document.documentElement.scrollHeight - window.innerHeight - window.scrollY <= tolerance;
}

function updateJumpToBottom() {
  jumpToBottom.hidden = conversationElement.hidden || !rendered.size || nearChatBottom();
}

// A Send changes the composer's height. Keep the place it was chosen from
// until its rows are read; clearing a draft is not the reader scrolling down.
let sendPlace = null, lastScroll = null;
const scrollPlace = () => ({y: window.scrollY, extent: document.documentElement.scrollHeight, viewport: window.innerHeight});

function canFollow() {
  return chatVisible() && !imageGallery && !selectingMessages && !editor &&
    !document.activeElement?.closest("article.message, .file-batch, #history-paging");
}

function followsNewest() {
  return canFollow() && (sendPlace ? sendPlace.atEnd : nearChatBottom());
}

// Images and previews find their height after the chat was scrolled to its end.
// Hold that end until the reader touches the chat or scrolls up.
let holdsNewest = false, gliding = false, newestPlace = null;

function showNewest(behavior = 'instant') {
  holdsNewest = true; gliding = behavior === 'smooth';
  window.scrollTo({top: document.documentElement.scrollHeight, behavior});
  newestPlace = scrollPlace();
}

// A page that got shorter pulls the view up by at most that much; further up is the reader.
function leftNewest(now) {
  const old = newestPlace;
  return !!old && now.viewport === old.viewport && now.y < old.y - Math.max(0, old.extent - now.extent) - 1;
}

function keepNewest() {
  // The browser reports a scroll in its next frame, so a layout change can arrive first.
  if (holdsNewest && leftNewest(scrollPlace())) holdsNewest = false;
  if (holdsNewest && canFollow() && sendPlace?.atEnd !== false && !nearChatBottom(1)) showNewest(gliding ? 'smooth' : 'instant');
}

function releaseSendPlace() {
  // A successful POST is not yet a timeline read. Failed/stale polls and pages
  // before the confirmed rows must not turn a shorter draft into reader travel.
  if (sendPlace && !sendPlace.sending && pager.completeRead >= sendPlace.afterRead &&
      Array.from(sendPlace.pending).every(id => rendered.has(id) || retracted.has(id))) sendPlace = null;
}

function readerTravelled() {
  const old = lastScroll, now = lastScroll = scrollPlace();
  if (chatVisible()) {
    if (nearChatBottom(1)) { gliding = false; holdsNewest = sendPlace?.atEnd !== false; newestPlace = now; }
    else if (leftNewest(now) || old && now.viewport === old.viewport && now.y < old.y && now.extent >= old.extent) holdsNewest = false;
  }
  if (!sendPlace || !old || now.viewport !== old.viewport) return;
  // A shorter page clamps upward, and a taller page can anchor downward.
  // Travel in the other direction belongs to the reader, who takes control.
  if (sendPlace.atEnd ? now.y < old.y && now.extent >= old.extent : now.y > old.y && now.extent <= old.extent) sendPlace = null;
}

function loadMessages() { return pager.poll(); }
function chatVisible() { return !conversationElement.hidden && !messagesElement.hidden; }
function confirmFeed(payload) {
  supportsEdit = Number.isSafeInteger(payload.next_edit_cursor) && payload.next_edit_cursor >= 0;
  for (const {article} of rendered.values()) for (const button of article.querySelectorAll('.edit-action')) button.hidden = !supportsEdit;
  for (const button of document.querySelectorAll('.message-result .edit-action')) button.hidden = !supportsEdit;
  refreshEditor(); renderRecallToolbar();
  welcomeGuide.hidden = false;
  connectionElement.textContent = 'Local'; connectionError = ''; renderStatus();
}
function applyHistory(page, initial) {
  currentEdits.commit(page); followSenderProfiles(page.messages); favorites.seedHistory(page, initial); messageTags.seedHistory(page, initial);
  timelineVirtualizer.mutate(() => { for (let i=page.messages.length-1; i>=0; --i) renderMessage(page.messages[i]); });
  senderRuns.refresh();
  historyError = '';
  if (initial) { confirmFeed(page); initialNeedsBottom = !!page.messages.length; }
}
function applyFeed(page, limit, more) {
  const follow = followsNewest(), place = page.edited_messages?.length ? editScrollPlace() : null;
  currentEdits.commit(page);
  followSenderProfiles([...page.messages, ...(page.edited_messages || [])]);
  if (page.messages.length || page.edited_messages?.length || page.retracted_ids?.length) timelineVirtualizer.mutate(() => {
    for (const id of page.retracted_ids || []) removeMessage(id);
    for (const message of page.edited_messages || []) receiveEdit(message, page.next_cursor);
    for (const message of page.messages) renderMessage(message);
  });
  currentEdits.advanced(page.next_cursor);
  if (page.messages.length || page.edited_messages?.length || page.retracted_ids?.length) messageSearch.markChanged();
  timelineFilter.feedChanged(page);
  if (pager.liveOnly) notifications.openFeed(page.messages);
  const moreStars = favorites.readPage(page, limit, more);
  confirmFeed(page);
  senderRuns.refresh();
  if (follow && page.messages.length) showNewest(page.messages.length === 1 ? 'smooth' : 'instant');
  if (!page.messages.length || !follow) restoreEditPlace(place, page.edited_messages?.length > 0);
  return messageTags.readPage(page, limit) || moreStars;
}
function rememberSent(place, message) {
  if (!place) return;
  if (typeof message.id === "string" && message.id) place.pending.add(message.id);
  // Without an ID, wait for a fresh read to reach the end of the feed. A poll
  // already in flight, a failed read or a full intermediate page is not enough.
  else place.afterRead = Math.max(place.afterRead, pager.readSerial + 1);
}

async function sendText(text, expiresIn = 0, replyTo = '', replyGroup = false) {
  const generation = authGeneration;
  const response = await authenticatedFetch("/api/v1/messages/text", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({text, ...(expiresIn ? {expires_in: expiresIn} : {}), ...(replyTo ? {reply_to:replyTo} : {}), ...(replyTo && replyGroup ? {reply_to_group:true} : {})}),
    signal: authController.signal,
  });
  if (generation !== authGeneration) return false;
  if (response.status === 401) connectionLost();
  if (!response.ok) throw new Error(await readError(response));
  // A successful status confirms the send even if its receipt is unreadable.
  return await response.json().catch(() => ({})) || {};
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
      // Reject an answer whose final URL differs from the requested Ferry URL.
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

async function uploadMediaFile(file, batch, identity) {
  // Include the response body in the deadline; the short JSON receipt timeout
  // would prematurely abandon a legitimate multi-MiB file on a slow LAN.
  const controller = new AbortController(), abort = () => controller.abort();
  identity.throwIfAborted(); identity.addEventListener('abort', abort, {once:true});
  const timer = setTimeout(abort, 5 * 60 * 1000), {signal} = controller;
  try {
    const form = new FormData(); form.append('file', file, file.name);
    const response = await authenticatedFetch('/api/v1/messages/file', {method:'POST', body:form,
      headers:batch ? {'X-Ferry-Batch-ID':batch} : {}, signal});
    signal.throwIfAborted();
    if (response.status === 401) { connectionLost(); identity.throwIfAborted(); }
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

async function sendFile(file, batchID = '', signal = authController.signal, onProgress = null, expiresIn = 0) {
  const error = fileSizeError(file);
  if (error) throw new Error(error);
  const generation = authGeneration;
  const form = new FormData();
  form.append("file", file, file.name);
  const response = await authenticatedFetch("/api/v1/messages/file", { method: "POST", headers: {...(batchID ? {"X-Ferry-Batch-ID":batchID} : {}), ...(expiresIn ? {"X-Ferry-Expires-In":String(expiresIn)} : {})}, body: form, signal, ...(onProgress ? {transport: progressTransport(onProgress)} : {}) });
  if (generation !== authGeneration) return false;
  if (response.status === 401) connectionLost();
  if (!response.ok) throw new Error(await readError(response));
  // A successful status confirms the send even if its receipt is unreadable.
  return await response.json().catch(() => ({})) || {};
}

async function loadSession() {
  if (!localGate.open || document.hidden || sessionLoading === authGeneration) return;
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
      composerDraft.retire();
      await beginAccess();
      return;
    }
    if (!response.ok) throw new Error(await readError(response));
    const payload = await response.json();
    if (generation !== authGeneration || token !== deviceToken) return;
    await showApp(payload.device, payload.max_file_bytes, response.headers, payload.link_previews, payload.max_image_bytes);
    await loadMessages();
  } catch (error) {
    if (generation !== authGeneration || token !== deviceToken || error.name === "AbortError") return;
    showAccess(error.message, false);
    connectionElement.textContent = "Offline";
  } finally {
    if (sessionLoading === generation) sessionLoading = null;
  }
}

async function beginAccess() {
  if (!localGate.open || document.hidden) return;
  const signal = authController.signal;
  try {
    const response = await fetch("/api/v1/access", { cache: "no-store", signal });
    if (!response.ok) throw new Error(await readError(response));
    const payload = await response.json();
    if (signal.aborted || !localGate.open) return;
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
    if (signal.aborted || !localGate.open) return;
    showAccess(error.message, false);
    connectionElement.textContent = "Offline";
  }
}

function showJoinFailure(error) {
  if (!localGate.open || document.hidden || error.name === "AbortError") return;
  const passwordRequired = error.code === "invalid_password";
  const keepPasswordField = passwordRequired || !passwordField.hidden;
  showAccess(error.message, true, keepPasswordField);
  if (!passwordRequired) connectionElement.textContent = "Offline";
}

async function joinAccess(password) {
  if (!localGate.open || document.hidden) return;
  const signal = authController.signal;
  if (!storageWritable()) throw new Error("Browser storage is unavailable. Enable site storage before connecting this device.");
  const response = await fetch("/api/v1/access/join", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Ferry-Device-Kind": localDeviceKind },
    body: JSON.stringify({ device_name: deviceNameInput.value, password }), signal,
  });
  if (!response.ok) throw await responseError(response);
  const payload = await response.json();
  if (signal.aborted || !localGate.open) return;
  accessPasswordInput.value = "";
  composerDraft.retire(); // A confirmed replacement Join retires only the prior connection.
  resetTimeline();
  deviceToken = payload.token;
  storageError = storeToken(payload.token) ? "" : "Browser storage is unavailable. Keep this tab open until you reconnect.";
  // Join's legacy receipt stays unchanged. Read Session for the current file
  // limit and capabilities before enabling the composer.
  const generation = authGeneration, token = deviceToken;
  try {
    const session = await authenticatedFetch("/api/v1/session", {cache: "no-store", signal: authController.signal});
    if (generation !== authGeneration || token !== deviceToken) return;
    if (!session.ok) throw new Error(await readError(session));
    const joined = await session.json();
    if (generation !== authGeneration || token !== deviceToken) return;
    await showApp(joined.device, joined.max_file_bytes, session.headers, joined.link_previews, joined.max_image_bytes);
    await loadMessages();
  } catch (error) {
    if (generation !== authGeneration || token !== deviceToken || error.name === "AbortError") return;
    // Keep the confirmed credential. Polling may retry this read, never Join.
    showAccess(error.message, false);
    connectionElement.textContent = "Offline";
  }
}

function pollServer() {
  if (!localGate.open) return;
  notifications.tick();
  if (currentDevice) {
    if (!document.hidden || notifications.followsOpen) loadMessages();
    if (document.hidden) return;
    void sidebarLayout.footer.poll();
    void timelines.refresh();
    if (!localAI.ordinary || activeView === 'settings') void localAI.refresh();
    agentProgress.sync();
  } else if (deviceToken && !document.hidden) {
    loadSession();
  }
}

accessForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  const submit = accessForm.querySelector("button[type=submit]");
  submit.disabled = true;
  accessError.textContent = "";
  const generation = authGeneration;
  try {
    await joinAccess(accessPasswordInput.value);
  } catch (error) {
    if (generation === authGeneration) showJoinFailure(error);
  } finally {
    if (generation === authGeneration) submit.disabled = false;
  }
});

function stopDeviceReads() {
  clearInterval(devicesTimer); devicesTimer = null;
  deviceListing = null;
  if (devicesRead) {
    clearTimeout(devicesRead.timer);
    devicesRead.controller.abort();
    devicesRead = null;
  }
  devicesDue = 0;
}

// Advance the received server-relative ages without consulting the viewer's clock.
function renderDeviceTimes() {
  if (!deviceListing) return;
  const elapsed = performance.now() - deviceListing.received;
  for (const {device, meta, age} of deviceListing.rows) {
    const presence = FerryPresence.presenceText(age, elapsed);
    meta.textContent = device.id === currentDevice?.id ? "This device" :
      `Connected ${FerryTimeDisplay.format(device.created_at, 'date')}${presence ? ` · ${presence}` : ''}`;
  }
}

// Tick ages each second and read the list every ten seconds only while Devices
// is visible. A slow read cannot overlap the next poll or repaint a later visit.
function loadDevices(force = false) {
  if (!localGate.open || document.hidden || !currentDevice || activeView !== "devices") return;
  if (force) stopDeviceReads();
  if (devicesTimer === null) devicesTimer = setInterval(() => {
    if (!localGate.open || document.hidden || !currentDevice || activeView !== "devices") { stopDeviceReads(); return; }
    renderDeviceTimes();
    void loadDevices();
  }, 1000);
  if (devicesRead) return devicesRead.promise;
  if (performance.now() < devicesDue) return;
  devicesDue = performance.now() + 10_000;
  const generation = authGeneration;
  const read = devicesRead = {controller: new AbortController(), timer: null, promise: null};
  const current = () => devicesRead === read && generation === authGeneration && localGate.open &&
    !document.hidden && activeView === "devices" && !read.controller.signal.aborted;
  read.timer = setTimeout(() => {
    if (!current()) return;
    devicesStatus.textContent = "Could not refresh devices. Trying again while this page is open.";
    read.controller.abort();
    devicesRead = null;
  }, 10_000);
  read.promise = (async () => {
    try {
      const response = await authenticatedFetch("/api/v1/devices", {cache: "no-store", signal: read.controller.signal});
      if (!current()) return;
      if (response.status === 401) { connectionLost(); return; }
      if (!response.ok) throw new Error(await readError(response));
      const payload = await response.json();
      if (!current()) return;
      if (!Array.isArray(payload.devices)) throw new Error("The server returned an unreadable device list.");
      renderDevices(payload.devices, Date.parse(payload.server_time));
      devicesStatus.textContent = "";
    } catch (error) {
      if (current() && error.name !== "AbortError") devicesStatus.textContent = error.message;
    } finally {
      clearTimeout(read.timer);
      if (devicesRead === read) devicesRead = null;
    }
  })();
  return read.promise;
}

function renderDevices(devices, serverTime) {
  deviceListing = {received: performance.now(), rows: []};
  const rows = new Map(Array.from(deviceList.children, row => [row.dataset.deviceId, row]));
  for (const device of devices) {
    let row = rows.get(device.id);
    rows.delete(device.id);
    if (!row) {
      row = document.createElement("div");
      row.className = "device-row";
      row.dataset.deviceId = device.id;
      const copy = document.createElement("div");
      const name = document.createElement("div");
      name.className = "device-name";
      const meta = document.createElement("div");
      meta.className = "device-meta";
      meta.setAttribute("aria-live", "off");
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
          const eligible = () => generation === authGeneration && revoke.isConnected && !revoke.disabled && !devicesPage.hidden;
          if (!eligible() || await requestConfirmation({title: `Revoke “${device.name}”?`,
            message: 'It will be disconnected from this server and must join again to use Ferry. API tokens it issued will stop working.',
            action: 'Revoke device', destructive: true, returnFocus: revoke, isCurrent: eligible}) !== true || !eligible()) return;
          revoke.disabled = true;
          try {
            const result = await authenticatedFetch(`/api/v1/devices/${device.id}`, {method: "DELETE", signal: authController.signal});
            if (generation !== authGeneration) return;
            if (result.status === 401) { connectionLost(); return; }
            if (!result.ok) throw new Error(await readError(result));
            await loadDevices(true);
          } catch (error) {
            if (generation !== authGeneration || error.name === "AbortError") return;
            devicesStatus.textContent = error.message;
            revoke.disabled = false;
          }
        });
        row.append(revoke);
      }
      deviceList.append(row);
    }
    const name = row.querySelector(".device-name"), label = `${device.name}\n${device.display_name ?? ""}`;
    // The list sits in a live region: rewrite a name only when it changed.
    if (name.dataset.label !== label) {
      name.dataset.label = label;
      if (device.display_name) {
        const profile = document.createElement("span");
        profile.className = "device-profile-name"; profile.textContent = device.display_name;
        name.replaceChildren(device.name, " ", profile);
      } else name.textContent = device.name;
    }
    deviceListing.rows.push({device, meta: row.querySelector(".device-meta"), age: FerryPresence.ageAt(device, serverTime)});
  }
  for (const row of rows.values()) row.remove();
  renderDeviceTimes();
}

// Updating a display zone repaints only timestamp text/metadata. Editors,
// selections, media, row identity and the virtualized backlog stay in place.
let renderedTimeZone = null;
function renderTimeDisplay() {
  FerryTimeDisplay.setZone(preferences['custom-time-zone'] ? preferences['device-time-zone'] : null);
  if (renderedTimeZone !== FerryTimeDisplay.zone) {
    renderedTimeZone = FerryTimeDisplay.zone;
    FerryTimeDisplay.refresh();
    for (const {article} of rendered.values()) if (!article.isConnected) { FerryTimeDisplay.refresh(article); expiryBadges.refresh(article); }
    expiryBadges.refresh();
    renderDeviceTimes();
  }
  timeZoneSettings.sync();
}
const timeZoneSettings = createTimeZoneSettings({
  root:document.querySelector('#time-display-settings'), preferences,
});
// The browser has no time-zone-change event. Refresh local labels when returning
// to the page or opening Settings, without polling the server.
document.addEventListener('visibilitychange', () => {
  if (!document.hidden) renderTimeDisplay();
});
window.addEventListener('focus', renderTimeDisplay);

const accessSettings = createAccessSettings({
  writeSignal: () => authController.signal,
  form: document.querySelector("#shared-access-settings"), request: authenticatedFetch,
  session: () => currentDevice && localGate.open && deviceToken && (storageError || deviceToken === readStoredToken()) ? `${authGeneration}:${deviceToken}` : null,
  active: () => localGate.open && activeView === "settings" && !settingsPage.hidden,
  lostSession: () => connectionLost(), readError,
});
const fileLimitSettings = createFileLimitSettings({
  form: document.querySelector("#file-limit-settings"), request: authenticatedFetch,
  active: () => currentDevice && localGate.open && activeView === "settings" && !settingsPage.hidden,
  session: () => authGeneration, writeSignal: () => authController.signal,
  lostSession: () => connectionLost(),
  applied: bytes => { serverFileLimit = bytes; },
});
const imageLimitSettings = createImageLimitSettings({
  form: document.querySelector("#image-limit-settings"), request: authenticatedFetch,
  active: () => currentDevice && localGate.open && activeView === "settings" && !settingsPage.hidden,
  session: () => authGeneration, capable: () => supportsImageLimit, writeSignal: () => authController.signal,
  lostSession: () => connectionLost(), applied: bytes => { serverImageLimit = bytes; renderImageLimitHint(); }, changed: renderSettingsExample,
});
const linkPreviewSettings = createLinkPreviewSettings({
  toggle: document.querySelector("#link-previews"), status: document.querySelector("#link-previews-status"), request: authenticatedFetch,
  active: () => currentDevice && localGate.open && activeView === "settings" && !settingsPage.hidden,
  session: () => authGeneration, writeSignal: () => authController.signal,
  lostSession: () => connectionLost(),
  applied: enabled => { if (serverLinkPreviews !== enabled) { serverLinkPreviews = enabled; linkPreviewsChanged(); } },
});
const profiles = createProfileSettings({
  invalidateCrop: () => photoCrop.discard(),
  writeSignal: () => authController.signal,
  form: document.querySelector("#profile-settings"), request: authenticatedFetch,
  session: () => currentDevice && localGate.open && deviceToken && (storageError || deviceToken === readStoredToken()) ? `${authGeneration}:${deviceToken}` : null,
  device: () => currentDevice, active: () => localGate.open && activeView === "settings" && !settingsPage.hidden,
  capable: () => supportsProfiles, lostSession: () => connectionLost(), readError,
  changed: values => {
    Object.assign(currentDevice, values);
    const profile = {...senderProfiles.get(currentDevice.id)};
    if (Object.hasOwn(values, 'display_name')) profile.name = values.display_name;
    if (Object.hasOwn(values, 'photo')) profile.photo = values.photo;
    updateSenderProfiles(new Map([[currentDevice.id, profile]]));
  },
});
const photoCrop = createPhotoCrop({readBase: () => profiles.cropBase(), save: value => profiles.savePhoto(value), notice: profiles.notice});
// Devices stops its reads while hidden; coming back resumes them.
document.addEventListener("visibilitychange", () => { if (document.hidden) photoCrop.discard(); else void loadDevices(true); });
function renderImageLimitHint() {
  document.querySelector('#images-hint').textContent = (supportsImageLimit ?
    `New photos up to ${FerryImageLimit.format(serverImageLimit)} are sent as images; larger photos are sent as files. ` :
    'Update the Ferry server to choose how large new photos can be. ') +
    'Photos sent as files stay download-only. Older messages without an image setting keep their 8 MiB preview limit.';
}
function renderSettingsExample() {
  renderTimelineExample({...preferences, links: serverLinkPreviews ? 'card' : 'address',
    imageLimit:imageLimitSettings.draftBytes ?? (supportsImageLimit ? serverImageLimit : FerryImageLimit.legacyPreviewBytes)});
}
browserSettings.bind(id => {
  if (id === 'custom-time-zone' || id === 'device-time-zone') { renderTimeDisplay(); return; }
  renderSettingsExample();
  if (id === 'show-tags') { messageTags.preferenceChanged(); if (activeView === 'tags' && !preferences['show-tags']) selectView('timeline'); return; }
  if (id === 'show-expiry') { expiryComposer.reset(); updateComposer(); return; }
  if (id === 'show-auto-cleanup') { syncAutoCleanup(); return; }
  if(id==='play-bar'){FerryMedia.check();return;}
  if(id==='show-media-players')FerryMedia.stop();
  if (id === 'images' || id === 'group-files') imageGallery?.close();
  favorites.preferenceChanged(id); messageSearch.preferenceChanged(id); timelineFilter.preferenceChanged(id);
  if (id === 'group-files') { contextActions.close(); batches.refresh(); }
  if (id === 'show-favorites') {
    document.documentElement.classList.toggle('no-favorites', !preferences['show-favorites']);
    if (activeView === 'favorites' && !preferences['show-favorites']) selectView('timeline');
    renderRecallToolbar(); return;
  }
  if (id === "storage-enabled" || id === "storage-style") sidebarLayout.footer.appearance();
  if (id === "images" || id === "show-media-players") {
    timelineVirtualizer.mutate(() => {
      for (const {message,body} of rendered.values()) if (message.kind === 'file') displayFile(body,message);
    });
    timelineVirtualizer.refresh({measure:true});
  }
  if (id === 'auto-youtube-thumbnails') linkPreviewsChanged();
  resizeComposer();
});
renderSettingsExample();
renderTimeDisplay();
function openTagsPage() {
  selectView("tags");
  if (!tagsPage.hidden) document.querySelector("#tags-title").focus({preventScroll: true});
}
tagsButton.addEventListener("click", openTagsPage);

document.querySelector('#tags-page .back-to-chat').addEventListener('click', () => { selectView('timeline'); tagsButton.focus({preventScroll:true}); });
timelineButton.addEventListener("click", () => selectView("timeline"));
settingsButton.addEventListener("click", event => {
  selectView("settings");
  if (!settingsPage.hidden) document.querySelector("#settings-title").focus({preventScroll: event.detail !== 0});
});
for (const link of settingsPage.querySelectorAll(".settings-index a")) link.addEventListener("click", event => {
  if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.altKey || event.shiftKey) return;
  event.preventDefault();
  const heading = document.getElementById(link.hash.slice(1));
  heading.focus({preventScroll: true});
  heading.scrollIntoView({block: "start"});
});
document.querySelector('#profile-button').addEventListener('click', () => {
  if (!localGate.open || !currentDevice) return;
  if (settingsPage.hidden) selectView('settings');
  if (settingsPage.hidden) return;
  document.querySelector('#profile-title').focus();
  document.querySelector('#profile-settings').scrollIntoView({block: 'nearest'});
});
deviceButton.addEventListener("click", openDevices);
welcomeConnectButton.addEventListener("click", openDevices);

async function openDevices() {
  if (!localGate.open || document.hidden || !currentDevice) return;
  selectView("devices");
  devicesStatus.textContent = "";
  const generation = authGeneration;
  try {
    await loadDevices(true);
  } catch (error) {
    if (generation !== authGeneration || error.name === "AbortError") return;
    devicesStatus.textContent = error.message;
  }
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
  if (!localGate.open || document.hidden || !currentDevice || sendProgress || sendingText || voice.busy || document.querySelector('dialog[open]') || (!total && !text.trim())) return;
  if (replyQuote.state && !replyQuote.sync(replyContext(), false)) return;
  // Sample before status, queue or draft changes resize the page. If an earlier
  // Send is still waiting to appear, keep its place and confirmed rows too.
  const place = {
    atEnd: sendPlace?.atEnd ?? nearChatBottom(),
    pending: new Set(sendPlace?.pending),
    afterRead: sendPlace?.afterRead ?? 0,
    sending: true,
  };
  sendPlace = place;
  lastScroll = scrollPlace();
  imageSendNotice = "";
  try {
    if (localAI.ordinary) await sendOrdinary(total, text, place);
    else {
      notifications.agentTurn(localAI.capability);
      if (total) { setAttachmentMenuOpen(false); await interactions.sendMedia(); }
      else await interactions.sendDraft();
    }
  } finally {
    place.sending = false;
    if (sendPlace === place) releaseSendPlace();
  }
});

// One Send publishes the queued files in order, then the words as the message after them.
async function sendOrdinary(total, text, place) {
  const words = !!text.trim();
  // "Keep as text" can leave a draft the server must refuse; say how to send it instead.
  if (words && new Blob([text]).size > 65536) {
    attachmentError = sendResult = "";
    sendError = "Text is limited to 64 KiB. Shorten it, or cut it and paste it again to queue it as a .txt file. Your draft was kept.";
    return renderStatus();
  }
  const generation = authGeneration, expiry = expiryComposer.seconds;
  const draftSnapshot = words ? composerDraft.capture() : null;
  const typing = document.activeElement === textInput;
  let expiryIgnored = false;
  const cancel = new AbortController(), identity = authController.signal, relay = () => cancel.abort();
  identity.addEventListener('abort', relay, {once: true});
  if (total) sendCancel = cancel;
  attachmentError = sendError = sendResult = "";
  if (total) {
    sendProgress = "Sending…";
  } else {
    sendingText = true;
    activityStatus = "Sending…";
  }
  setAttachmentMenuOpen(false);
  updateComposer();
  renderStatus();
  let confirmed = 0;
  const images = total ? captureImageSendResults([...attachmentQueue.children]) : null;
  try {
    if (total) {
      // Lock this Send to the queue as it was when Send was pressed. Each file is
      // acknowledged before the next starts; a failure leaves it and the rest queued.
      const fresh = [...attachmentQueue.children].filter(chip => !queuedBatchIDs.has(chip));
      const batchID = fresh.length > 1 ? Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2,'0')).join('') : '';
      for (const chip of fresh) { queuedBatchIDs.set(chip, batchID); queuedExpiry.set(chip, expiry); }
      attachmentQueue.scrollLeft = 0; // The file in flight is the first tile.
      for (let i = 0; i < total; i++) {
        const chip = attachmentQueue.firstElementChild;
        const file = queuedFiles.get(chip), expiresIn = queuedExpiry.get(chip);
        sendProgress = `Sending ${i + 1} of ${total}: ${file.name}…`;
        const upload = uploadState = {index: i, total, name: file.name, part: 0};
        renderStatus();
        const message = await sendFile(file, queuedBatchIDs.get(chip), cancel.signal, part => {
          if (uploadState !== upload) return;
          upload.part = part; renderUpload();
        }, expiresIn);
        if (!message || generation !== authGeneration) return;
        rememberSent(place, message);
        images.confirm(chip, message);
        chip.remove(); releaseTile(chip);
        confirmed++;
        // Stop the tail if an older server did not honor this send's requested expiry.
        if (expiresIn && typeof message.expires_at !== 'string') { expiryIgnored = true; break; }
      }
      uploadState = null;
      if (words && !expiryIgnored) cancel.signal.throwIfAborted();
      if (total > 1 && !expiryIgnored) sendResult = `Sent ${total} files.`;
      sendProgress = "Sending…"; renderStatus();
    }
    if (words && !expiryIgnored) {
      const quote = replyQuote.state;
      if (quote && !quote.row) return;
      const message = await sendText(text, expiry, quote?.message.id, !!quote?.group);
      if (!message || generation !== authGeneration) return;
      rememberSent(place, message);
      if (quote) replyQuote.clear(quote.key);
      composerDraft.confirmed(draftSnapshot);
      resizeComposer();
      expiryIgnored = expiry > 0 && typeof message.expires_at !== 'string';
    }
    if (expiryIgnored) sendError = EXPIRY_IGNORED;
    else expiryComposer.sent();
  } catch (error) {
    if (generation !== authGeneration) return;
    const remaining = attachmentQueue.childElementCount, file = queuedFiles.get(attachmentQueue.firstElementChild);
    // A network failure leaves unknown whether the server stored it.
    const unsure = error instanceof TypeError ? `${/[.!?]$/.test(error.message) ? "" : "."} Check your timeline before retrying.` : "";
    if (total && !remaining && cancel.signal.aborted) {
      sendResult = "Sending cancelled. The files were sent; your text was not.";
    } else if (total && !remaining) {
      sendResult = "";
      sendError = `The files were sent, but not your text: ${error.message}${unsure}`;
    } else if (total && cancel.signal.aborted) {
      sendResult = `Sending cancelled. Sent ${total - remaining} of ${total}; ${remaining} still queued.`;
      if (file && uploadState?.part >= 1) sendResult += ` “${file.name}” may have arrived: check your timeline before sending it again.`;
    } else if (total) {
      attachmentError = `Sent ${total - remaining} of ${total}; ${remaining} still queued. Stopped on “${file.name}”: ${error.message}${unsure}`;
    } else {
      sendError = error.message;
    }
    // Show at once the files that did arrive; otherwise there is nothing new to load.
    if (!confirmed) return;
  } finally {
    identity.removeEventListener('abort', relay);
    const cancelFocused = document.activeElement === sendCancelButton;
    if (sendCancel === cancel) { sendCancel = null; uploadState = null; }
    if (generation === authGeneration) {
      sendProgress = "";
      if (sendingText) activityStatus = "";
      sendingText = false;
      images?.show();
      updateComposer();
      renderStatus();
      // Enter sent it from the field the Send had to lock: typing goes on there.
      if (total && typing && (cancelFocused || document.activeElement === document.body)) textInput.focus({preventScroll: true});
      else if (cancelFocused) composer.focus({preventScroll: true});
    } else renderUpload();
  }
  // A poll already in flight may have read before the POST was confirmed.
  if (generation === authGeneration) await pager.refresh();
}

textInput.addEventListener("input", () => {
  composerDraft.edited();
  interactions.inputChanged();
  if (attachmentError || sendResult) setAttachmentError("");
  updateComposer();
  resizeComposer();
});

textInput.addEventListener("paste", async (event) => {
  if (event.defaultPrevented || !event.cancelable) return;
  const image = pastedImage(event);
  if (image) { event.preventDefault(); stageAttachments([image]); return; }
  if (!preferences["offer-long-paste"] || replyQuote.state) return;
  const text = event.clipboardData?.getData("text/plain");
  if (!text || new Blob([text]).size <= 65536) return;
  const visit = confirmationVisit, generation = authGeneration;
  const live = () => confirmationIsCurrent(visit, generation) && !sendProgress && !textInput.disabled && !textInput.readOnly;
  // Anything this view cannot offer stays an ordinary paste.
  if (!live()) return;
  // Read only the data carried by this explicit Paste; never re-read the clipboard.
  event.preventDefault();
  if (preferences["long-paste"] === "ask") {
    const {value, selectionStart: start, selectionEnd: end, selectionDirection: direction} = textInput;
    const accepted = await requestConfirmation({
      title: "Queue pasted text as a file?",
      message: "This keeps long text in a .txt attachment. Nothing is sent until you choose Send.",
      action: "Queue .txt file", cancelLabel: "Keep as text", destructive: false, returnFocus: textInput,
      isCurrent: () => live() && textInput.value === value && textInput.selectionStart === start && textInput.selectionEnd === end,
    });
    if ((accepted !== true && accepted !== false) || !live() || document.activeElement !== textInput ||
        textInput.value !== value || !preferences["offer-long-paste"] || preferences["long-paste"] !== "ask") return;
    textInput.setSelectionRange(start, end, direction);
    if (!accepted) {
      textInput.setRangeText(text.replace(/\r\n?/g, "\n"), start, end, "end");
      textInput.dispatchEvent(new InputEvent("input", {bubbles: true, inputType: "insertFromPaste", data: text}));
      return;
    }
  }
  const stamp = new Date().toISOString().replace(/[:.]/g, "-");
  stageAttachments([new File([text], `Pasted-${stamp}.txt`, {type: "text/plain;charset=utf-8"})]);
});

// This explicit shortcut searches newest-first metadata, not just the rows
// still mounted by virtualization. It never changes a poll cursor or sends text.
let lastOwnEditRequest = null;
async function editLastOwnMessage() {
  if (lastOwnEditRequest) return;
  const identity = currentDevice, visit = confirmationVisit, owner = authController.signal;
  const controller = new AbortController(), {signal} = controller;
  const allowed = () => currentDevice === identity && identity && localGate.open && timelines.ready && supportsEdit &&
    !document.hidden && chatVisible() && confirmationVisit === visit && !textInput.value &&
    document.activeElement === textInput && !editor && !selectingMessages && !recallingSelection &&
    !sendProgress && !sendingText && !voice.busy && !document.querySelector('dialog[open]');
  if (!allowed()) return;
  lastOwnEditRequest = controller;
  const abort = () => controller.abort(), hide = () => { if (document.hidden) abort(); };
  owner.addEventListener('abort', abort, {once:true});
  textInput.addEventListener('input', abort); textInput.addEventListener('blur', abort);
  document.addEventListener('visibilitychange', hide);
  const own = message => message.kind === 'text' && typeof message.text === 'string' &&
    message.is_current_device === true && !retracted.has(message.id);
  try {
    let found;
    if (supportsHistory) {
      let before = 0;
      while (allowed()) {
        const page = await FerryTransfer.bounded(signal, s => readCurrentOriginals(
          '/api/v1/messages?history=timeline&limit=50' + (before ? '&before=' + before : ''), s));
        signal.throwIfAborted();
        if (!allowed()) return;
        validateResultPage(page, before, 'editable message history');
        currentEdits.commit(page);
        found = page.messages.find(own);
        if (found || !page.has_more) break;
        before = page.next_before;
      }
    } else {
      // An older editing-capable server has only a forward feed. Walk it
      // independently so an unsuccessful read cannot drain/retry the pager.
      let after = 0;
      while (allowed()) {
        const page = await FerryTransfer.bounded(signal, s => readCurrentOriginals(
          '/api/v1/messages?after=' + after + '&limit=50', s));
        signal.throwIfAborted();
        if (!allowed()) return;
        if (!Array.isArray(page?.messages) || page.messages.length > 50 ||
            !Number.isSafeInteger(page.next_cursor) || page.next_cursor < after) throw new Error('Invalid message feed.');
        let previous = after;
        for (const message of page.messages) {
          if (!validSearchMessage(message) || message.sequence <= previous || message.sequence > page.next_cursor) {
            throw new Error('Invalid message feed order.');
          }
          previous = message.sequence;
        }
        currentEdits.commit(page);
        for (const message of page.messages) if (own(message)) found = message;
        if (page.messages.length < 50) break;
        if (page.next_cursor <= after) throw new Error('Invalid message feed cursor.');
        after = page.next_cursor;
      }
    }
    signal.throwIfAborted();
    if (!allowed()) return;
    if (!found) { setRecallResult('No editable message from this device in this timeline.'); return; }
    followSenderProfiles([found]);
    renderMessage(found);
    const row = rendered.get(found.id);
    if (!row || !own(row.message)) return;
    // Focus now deliberately leaves the composer; earlier user focus/input
    // changes cancel the lookup instead of stealing the user's new context.
    textInput.removeEventListener('blur', abort);
    focusTimelineMessage(found.id);
    openEditor(row.message, row.article, textInput);
    editor?.input.scrollIntoView({block:'nearest', behavior:'instant'});
  } catch (error) {
    if (!signal.aborted && allowed()) { sendError = 'Could not open the last message: ' + error.message; renderStatus(); }
  } finally {
    owner.removeEventListener('abort', abort);
    textInput.removeEventListener('input', abort); textInput.removeEventListener('blur', abort);
    document.removeEventListener('visibilitychange', hide);
    if (lastOwnEditRequest === controller) lastOwnEditRequest = null;
  }
}

textInput.addEventListener("keydown", (event) => {
  if (interactions.keydown(event)) return;
  if (document.querySelector("dialog[open]")) return;
  if (event.key === "ArrowUp" && !event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey &&
      !event.isComposing && event.keyCode !== 229 && !event.repeat && textInput.value === "") {
    event.preventDefault();
    void editLastOwnMessage();
    return;
  }
  if (event.key === "Enter" && !event.shiftKey && !event.altKey && !event.isComposing && event.keyCode !== 229 &&
      (preferences["enter-mode"] === "enter" || event.ctrlKey || event.metaKey)) {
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
  return !conversationElement.hidden && event.composedPath().includes(conversationElement);
}

// Suppress the browser's file navigation everywhere, but accept files only in the chat.
// Other drags keep their native default, including dropping text into the message field.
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
    stageAttachments(transfer.files);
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
chooseExpiryButton.addEventListener("click", () => {
  setAttachmentMenuOpen(false);
  expiryComposer.open();
});
for (const picker of [photoInput, fileInput]) {
  picker.addEventListener("change", () => {
    // Each selection appends to the queue; cancelling the picker changes nothing.
    stageAttachments(picker.files);
    picker.value = "";
  });
}
document.addEventListener("click", (event) => {
  if (!attachmentMenu.hidden && !attachmentPicker.contains(event.target)) setAttachmentMenuOpen(false);
});
document.addEventListener("keydown", (event) => {
  if (event.key === "Escape" && !attachmentMenu.hidden && !document.querySelector("dialog[open]")) {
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
window.addEventListener("storage", (event) => {
  if ((event.key === "ferry_device_token" || event.key === null) && deviceToken !== readStoredToken()) {
    invalidateConfirmation();
    sidebarLayout.footer.clear();
    accessSettings.close();
    fileLimitSettings.clear();
    imageLimitSettings.clear();
    photoCrop.discard();
    profiles.close();
    linkPreviewSettings.clear();
    if (localGate.open && deviceToken) {
      showAccess("The saved connection changed in another tab. Reload to use the current connection.");
    }
  }
});
window.addEventListener('pagehide', () => composerDraft.flush());
document.addEventListener('visibilitychange', () => { if (document.hidden) composerDraft.flush(); });
window.addEventListener("resize", resizeComposer);
window.addEventListener("scroll", () => { historyMotion.scrolled(); readerTravelled(); updateJumpToBottom(); }, { passive: true });
window.addEventListener("resize", updateJumpToBottom);
function updateComposerClearance(preserveEndZone = false) {
  const root = document.documentElement;
  const oldHeight = root.scrollHeight;
  const atEnd = preserveEndZone ? followsNewest() : nearChatBottom(1);
  conversationElement.style.setProperty("--composer-clearance", `${composerShell.offsetHeight + 8}px`);
  if (atEnd && root.scrollHeight > oldHeight) showNewest();
}
const chatLayout = new ResizeObserver((entries) => {
  // Keep the last message above even a multiline draft or attachment preview.
  for (const entry of entries) if (entry.target === composerShell && !composerShell.hidden) updateComposerClearance();
  keepNewest();
  lastScroll = scrollPlace(); // Layout changed, not the reader's intent.
  updateJumpToBottom();
});
chatLayout.observe(messagesElement);
chatLayout.observe(composerShell);
jumpToBottom.addEventListener("click", () => {
  if (jumpToBottom.hidden || composerShell.hidden || conversationElement.hidden) return;
  // Move keyboard navigation to the composer without opening a touch keyboard.
  composer.focus({ preventScroll: true });
  showNewest();
  updateJumpToBottom();
});

// The gate owns network activity. Keeping the draft and queue is safe only as
// an interface convenience: no encryption or device-token revocation occurs.
let pollTimer;
const localGate = createLocalGate({
  onOpen() {
    if (!storageError) deviceToken = readStoredToken();
    renderConnectSection();
    void loadSession();
    window.clearInterval(pollTimer);
    pollTimer = window.setInterval(pollServer, 1500);
  },
  onClose() {
    window.clearInterval(pollTimer);
    const interrupted = Boolean(sendProgress || sendingText);
    showAccess("", false); // Abort work and invalidate callbacks; keep the unsent draft.
    if (interrupted) sendError = "A send was interrupted. Check the timeline before sending the remaining draft or files again.";
    document.querySelectorAll(".viewer").forEach(viewer => viewer.dispatchEvent(new Event("click")));
    resetTimeline();
    syncTiles(false);
    deviceList.replaceChildren();
    currentDeviceElement.textContent = "";
  },
});
updateComposer();
resizeComposer();
localGate.check();

function confirmationScope(origin) {
  if (!localGate.open || document.hidden || !currentDevice || authController.signal.aborted ||
      !origin?.isConnected || origin.closest('[hidden]') || (!storageError && deviceToken !== readStoredToken())) return null;
  return authGeneration + ':' + confirmationVisit + ':' + activeView;
}
async function putFavorite(id, favorite, signal) {
  const response = await authenticatedFetch('/api/v1/messages/' + encodeURIComponent(id) + '/favorite', {
    method:'PUT', headers:{'Content-Type':'application/json'}, body:JSON.stringify({favorite}), signal,
  });
  signal.throwIfAborted();
  if (response.status === 401) connectionLost();
  if (!response.ok) throw new Error(await readError(response));
  return response.json();
}
async function readCurrentOriginals(path, signal) {
  return currentEdits.read(async () => {
    const response = await authenticatedFetch(path, {cache:'no-store', signal});
    signal.throwIfAborted();
  if (response.status === 401) connectionLost();
    if (!response.ok) throw new Error(await readError(response));
    return response.json();
  }, signal);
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
  return openTimelineOriginal(id, sequence, signal, () => activeView === 'favorites' && favorites.has(id));
}

async function openTimelineOriginal(id, sequence, signal, admitted, minVersion = 0) {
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
  const page = await currentEdits.read(async () => {
    current();
    const p = await readSearchJSON(pager.originalPath(sequence), signal); current();
    if (!Array.isArray(p?.messages) || p.messages.length > 1 || (p.messages.length && !validSearchMessage(p.messages[0]))) {
      throw new Error('Invalid timeline response. Try again.');
    }
    if (p.messages[0]?.id !== id || p.messages[0].sequence !== sequence) throw unavailable();
    return p;
  }, signal);
  current(); currentEdits.commit(page);
  // Filter hits contain no interactive markup. Never patch a stale original
  // with that partial snapshot merely to make its edit version look current.
  if (editVersion(page.messages[0]) < minVersion) throw new Error('The message changed. Try opening it again.');
  followSenderProfiles(page.messages);
  renderMessage(page.messages[0]);
  focusTimelineMessage(id);
}

function focusTimelineMessage(id) {
  const row = rendered.get(id)?.article; if (!row) return;
  resetTimelineFilter(); restoreChatPosition = null;
  selectView('timeline');
  timelineVirtualizer.reveal(row);
  batches.reveal(row);
  holdsNewest = gliding = false; // The reader went to this message.
  row.tabIndex = -1; row.scrollIntoView({block:'center', behavior:'instant'}); row.focus({preventScroll:true});
  historyMotion.sync();
  row.classList.add('message-located'); setTimeout(() => row.classList.remove('message-located'), 1800);
}

function checkSavedImagePreviews(force = false) {
  if (!currentDevice || !localGate.open || document.hidden || !imagePreviewCache.capable) return;
  void imagePreviewCache.reconcile(force).catch(error => {
    if (error.name !== 'AbortError') setAttachmentError('Saved image previews could not be checked. Reconnect to refresh them.');
  });
}
document.addEventListener('visibilitychange', () => {
  if (document.hidden) {
    imagePreviewCache.pause();
    for (const request of imageRequests.values()) request.abort();
  } else { checkSavedImagePreviews(true); resumeUncoveredFigures(); }
});
window.addEventListener('online', () => { imagePreviewCache.pause(); checkSavedImagePreviews(true); });
setInterval(() => checkSavedImagePreviews(), 60000);

async function readSearchJSON(path, signal) {
  const response = await authenticatedFetch(path, {cache: "no-store", signal});
  // A late 401 for an abandoned query must not disconnect a new session.
  signal.throwIfAborted();
  if (response.status === 401) connectionLost();
  if (!response.ok) throw await responseError(response);
  const page = await response.json();
  signal.throwIfAborted();
  return page;
}

function staleSearchHit(m) {
  // A file-menu edit does not change the filename or the search match.
  return retracted.has(m.id) || m.kind === 'text' && Math.max(editVersion(rendered.get(m.id)?.message), currentEdits.floor(m.id)) > editVersion(m);
}

function updateHistoryControls() {
  const legacy = pager.paused, hasPages = legacy || !!pager.before;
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
    showNewest();
  }
  historyMotion.sync();
  syncFilterDisabled();
  releaseSendPlace();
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
conversationElement.addEventListener('pointerdown', e => { if (scrollsChat(e.target)) holdsNewest = false; });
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

conversationElement.addEventListener('focusin', () => queueMicrotask(historyMotion.sync));

function canChangeFilter() {
  return currentDevice && timelines.ready && supportsHistory && !pager.opening && activeView === 'timeline' && !conversationElement.hidden &&
    !editor && !selectingMessages && !recallingSelection && !sendProgress && !voice.busy;
}
function resetTimelineFilter() {
  if (timelineFilter.active) timelineFilter.reset();
  messagesElement.hidden = false; syncFilterControls();
}
function syncFilterControls() {
  const {kinds, tags} = timelineFilter, entries = messageTags.filterTags();
  const types = kinds.map(kind => TYPE_FILTERS[kind]), disabled = !canChangeFilter();
  typeFilter.render({entries: Object.entries(TYPE_FILTERS).map(([value, label]) => ({value, label})), chosen: kinds, disabled, hidden: selectingMessages || !supportsHistory,
    text: !types.length ? 'All' : types.length === 1 ? types[0] : `${types[0]} +${types.length - 1}`,
    name: `Filter by type: ${types.length ? types.join(', ') : 'all'}`});
  const names = tags.map(id => entries.find(entry => entry.value === id)?.label || 'Tag');
  tagFilter.render({entries, chosen: tags, hidden: selectingMessages || !supportsHistory || !entries.length, disabled,
    text: !names.length ? 'Tags' : names.length === 1 ? names[0] : `${names.length} tags`, name: `Filter by tag: ${names.length ? names.join(', ') : 'all tags'}`});
  filterResetButton.hidden = !kinds.length && !tags.length; filterResetButton.disabled = disabled;
}
function syncFilterDisabled() {
  if (typeFilterButton.disabled === Boolean(canChangeFilter()) || !document.querySelector('#timeline-filter-menu').children.length) syncFilterControls();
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
  if (wasHidden && !composerShell.hidden) showComposer();
  updateHistoryControls(); updateJumpToBottom(); renderRecallToolbar();
  for (const [figure,request] of imageRequests) if (figure.closest('[hidden]')) request.abort();
  syncLinkPreviews();
}
function changeFilter({kinds, tags}) {
  if (!canChangeFilter() || document.hidden || document.querySelector('dialog[open]') ||
      !kinds.every(kind => Object.hasOwn(TYPE_FILTERS, kind)) || !tags.every(messageTags.filterTag)) {
    syncFilterControls(); return;
  }
  const same = (a, b) => a.length === b.length && a.every(value => b.includes(value));
  if (same(kinds, timelineFilter.kinds) && same(tags, timelineFilter.tags)) { syncFilterControls(); return; }
  const empty = !kinds.length && !tags.length;
  invalidateConfirmation(); imageGallery?.close(); touchY = null;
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

// The server's switch decides; off (the default) shows addresses only. The visible surface owns preview requests.
function syncLinkPreviews() {
  let root=null;
  if(currentDevice && localGate.open && !document.hidden && !document.querySelector('.viewer')){
    if(!conversationElement.hidden)root=messagesElement.hidden?document.querySelector('#timeline-filter-results'):messagesElement;
    else if(!searchPage.hidden)root=document.querySelector('#search-results');
    else if(!favoritesPage.hidden)root=document.querySelector('#favorites-results');
  }
  FerryMedia.check();
  FerryLinkPreview.setActiveView(serverLinkPreviews?root:null);
}
function linkPreviewsChanged() {
  renderSettingsExample();
  renderYouTubeAvailability(serverLinkPreviews);
  for (const {message,body} of rendered.values()) if(message.kind==='text') renderPreviewText(body,message);
  syncLinkPreviews();
}
function renderPreviewText(body,message){
  renderMessageLinks(body,message,{cards:serverLinkPreviews,videos:preferences['auto-youtube-thumbnails']},async(url,signal)=>{
    const response=await authenticatedFetch('/api/v1/messages/'+encodeURIComponent(message.id)+'/link-preview',{
      method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({url}),cache:'no-store',signal,
    });
    signal.throwIfAborted();
    if(response.status===401)connectionLost();
    return response;
  });
}
document.addEventListener('visibilitychange',syncLinkPreviews);

// The play bar's Go to message: the chat at the playing original, loading it first if needed.
async function openPlayingMessage(message, signal) {
  if (!pager.liveOnly && rendered.has(message.id)) return focusTimelineMessage(message.id);
  return openTimelineOriginal(message.id, message.sequence, signal, () => true);
}


document.addEventListener('visibilitychange', () => {
  if (document.hidden) { localAI.invalidate(); interactions.closeMenu(); }
  else if (currentDevice && (!localAI.ordinary || activeView === 'settings')) void localAI.refresh();
  updateComposer();
});
messagesElement.addEventListener('click', event => {
  if (event.target.closest?.('.reply-keyboard button')) notifications.agentTurn(localAI.capability);
}, true);
