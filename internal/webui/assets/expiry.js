// The duration list shared by message expiry and timeline auto-cleanup. Wire
// values are whole seconds, 60 … 31536000 (1 minute – 365 days); 0 means
// "Don't expire" / "Off".
const FerryDurations = (() => {
  const MINUTE = 60, HOUR = 3600, DAY = 86400, WEEK = 604800, MAX = 365 * DAY;
  const presets = Object.freeze([5 * MINUTE, HOUR, DAY, WEEK]);
  const units = Object.freeze([['minutes', 'Minutes', MINUTE], ['hours', 'Hours', HOUR], ['days', 'Days', DAY]]
    .map(([id, label, seconds]) => Object.freeze({id, label, seconds})));
  const valid = seconds => Number.isSafeInteger(seconds) && seconds >= MINUTE && seconds <= MAX;
  // 5m, 1h, 3d, 2w: weeks only for whole weeks. A value a larger unit cannot
  // show exactly (36 hours) keeps the next smaller exact unit (36h).
  function compact(seconds) {
    if (seconds >= DAY && seconds % WEEK === 0) return `${seconds / WEEK}w`;
    if (seconds >= DAY && seconds % DAY === 0) return `${seconds / DAY}d`;
    if (seconds >= HOUR && seconds % HOUR === 0) return `${seconds / HOUR}h`;
    return `${Math.floor(seconds / MINUTE)}m`;
  }
  // The long form used in menus and sentences: 5 minutes, 1 hour, 3 days, 2 weeks.
  function label(seconds) {
    const count = (n, unit) => `${n} ${unit}${n === 1 ? '' : 's'}`;
    if (seconds % WEEK === 0) return count(seconds / WEEK, 'week');
    if (seconds % DAY === 0) return count(seconds / DAY, 'day');
    if (seconds % HOUR === 0) return count(seconds / HOUR, 'hour');
    return count(Math.floor(seconds / MINUTE), 'minute');
  }
  // Time left, rounded down. Past due stays <1m until the server's recall removes the row.
  function remaining(ms) {
    if (!(ms >= MINUTE * 1000)) return '<1m';
    if (ms < HOUR * 1000) return `${Math.floor(ms / (MINUTE * 1000))}m`;
    if (ms < DAY * 1000) return `${Math.floor(ms / (HOUR * 1000))}h`;
    return `${Math.floor(ms / (DAY * 1000))}d`;
  }
  // A whole, unsigned number of the unit, or null outside 1 minute – 365 days.
  function custom(amount, unitID) {
    const text = String(amount).trim(), unit = units.find(u => u.id === unitID);
    if (!unit || !/^[0-9]{1,9}$/.test(text)) return null;
    const seconds = Number(text) * unit.seconds;
    return valid(seconds) ? seconds : null;
  }
  // The largest unit that shows the value exactly, to prefill Custom….
  function customParts(seconds) {
    if (!(seconds > 0)) return ['', 'minutes'];
    if (seconds % DAY === 0) return [String(seconds / DAY), 'days'];
    if (seconds % HOUR === 0) return [String(seconds / HOUR), 'hours'];
    return [String(Math.floor(seconds / MINUTE)), 'minutes'];
  }
  return {presets, units, valid, compact, label, remaining, custom, customParts,
    expiryLabel: seconds => seconds ? label(seconds) : "Don't expire", rangeProblem: 'Choose between 1 minute and 365 days.'};
})();

// Number + unit fields for a custom duration. value is null while they don't name one in range.
function createCustomDuration(name, changed) {
  const element = document.createElement('div');
  element.className = 'duration-custom';
  const amountLabel = document.createElement('label'), amount = document.createElement('input');
  amount.id = `${name}-amount`; amount.inputMode = 'numeric'; amount.autocomplete = 'off'; amount.maxLength = 9;
  amount.setAttribute('spellcheck', 'false');
  amountLabel.htmlFor = amount.id; amountLabel.textContent = 'Number';
  const unitLabel = document.createElement('label'), unit = document.createElement('select');
  unit.id = `${name}-unit`; unitLabel.htmlFor = unit.id; unitLabel.textContent = 'Unit';
  for (const u of FerryDurations.units) unit.append(new Option(u.label, u.id));
  const error = document.createElement('p');
  error.className = 'duration-error'; error.id = `${name}-error`; error.setAttribute('role', 'status');
  amount.setAttribute('aria-describedby', error.id);
  const amountField = document.createElement('div'), unitField = document.createElement('div');
  amountField.append(amountLabel, amount); unitField.append(unitLabel, unit);
  element.append(amountField, unitField, error);
  const value = () => FerryDurations.custom(amount.value, unit.value);
  function sync() {
    const problem = amount.value.trim() !== '' && value() === null;
    error.textContent = problem ? FerryDurations.rangeProblem : '';
    amount.setAttribute('aria-invalid', String(problem));
    changed?.();
  }
  amount.addEventListener('input', sync);
  unit.addEventListener('change', sync);
  return {element, get value() { return value(); },
    set(seconds) { [amount.value, unit.value] = FerryDurations.customParts(seconds); sync(); },
    set disabled(off) { amount.disabled = unit.disabled = off; },
    focus() { amount.focus(); amount.select(); }};
}

// Off / Don't expire, the presets and Custom… as one radio group.
function createDurationChoices(host, {offLabel, name, labelledBy, changed}) {
  const element = document.createElement('div');
  element.className = 'duration-choices';
  element.setAttribute('role', 'radiogroup'); element.setAttribute('aria-labelledby', labelledBy);
  const radios = [];
  function option(text, value) {
    const label = document.createElement('label'), input = document.createElement('input');
    input.type = 'radio'; input.name = name; input.value = value;
    input.addEventListener('change', sync);
    label.append(input, text); element.append(label); radios.push(input);
    return input;
  }
  option(offLabel, '0');
  for (const seconds of FerryDurations.presets) option(FerryDurations.label(seconds), String(seconds));
  const customRadio = option('Custom…', 'custom');
  const custom = createCustomDuration(name, () => changed?.());
  element.append(custom.element);
  host.append(element);
  function sync() { custom.element.hidden = !customRadio.checked; changed?.(); }
  const checked = () => radios.find(radio => radio.checked);
  return {element,
    get value() {
      const radio = checked();
      return !radio ? null : radio === customRadio ? custom.value : Number(radio.value);
    },
    set(seconds) {
      const preset = seconds === 0 || FerryDurations.presets.includes(seconds);
      for (const radio of radios) radio.checked = preset ? radio.value === String(seconds) : radio === customRadio;
      custom.set(preset ? 0 : seconds);
      sync();
    },
    set disabled(off) { for (const radio of radios) radio.disabled = off; custom.disabled = off; },
    focus() { (checked() || radios[0]).focus(); }};
}

// Timer + time left in a message metadata line. One shared ticker repaints
// every badge on the page (timeline, results and batch headers' copies).
const expiryBadges = (() => {
  let ticking = false;
  function paint(badge, now) {
    const due = Number(badge.dataset.due);
    badge.querySelector('.expiry-left').textContent = FerryDurations.remaining(due - now);
    badge.title = `Expires at ${FerryTimeDisplay.format(due, 'expiry')} · ${FerryTimeDisplay.zone}`;
    badge.querySelector('.sr-only').textContent = badge.title;
  }
  function refresh(root = document) {
    const now = Date.now();
    for (const badge of root.querySelectorAll('.expiry-badge')) paint(badge, now);
  }
  function create(expiresAt) {
    const due = typeof expiresAt === 'string' ? Date.parse(expiresAt) : NaN;
    if (!Number.isFinite(due)) return null;
    if (!ticking) {
      ticking = true;
      setInterval(refresh, 60000);
      document.addEventListener('visibilitychange', () => { if (!document.hidden) refresh(); });
    }
    const badge = document.createElement('span');
    badge.className = 'expiry-badge';
    badge.dataset.due = String(due);
    const left = document.createElement('span');
    left.className = 'expiry-left'; left.setAttribute('aria-hidden', 'true');
    const spoken = document.createElement('span');
    spoken.className = 'sr-only';
    badge.append(createIcon(['M20 13a8 8 0 1 1-16 0a8 8 0 1 1 16 0', 'M12 9v4l2 2', 'M10 3h4'], 'expiry-icon'), left, spoken);
    paint(badge, Date.now());
    return badge;
  }
  return {create, refresh, attach(time, expiresAt) { const badge = create(expiresAt); if (badge) time.after(badge); }};
})();

// The composer's expiry for the next send. It follows this browser's default
// until the user picks another value; a confirmed send, a disconnect or a
// timeline switch (a new document) returns it to the default.
function createExpiryComposer({canChoose}) {
  const key = 'ferry.web.v1.default-expiry'; // Stored like the other display preferences.
  const $ = id => document.getElementById(id);
  const picker = $('expiry-picker'), button = $('expiry-button'), value = $('expiry-value'), note = $('expiry-note');
  // On a narrow composer the timer lives in the "+" menu, and "+" takes the focus back.
  const attach = $('attach'), chooser = $('choose-expiry');
  const trigger = () => getComputedStyle(button).visibility === 'hidden' ? attach : button;
  const menu = createMenuButton(button, $('expiry-menu'), trigger);
  const presets = Array.from($('expiry-menu').querySelectorAll('[data-seconds]')), customItem = $('expiry-custom');
  const customDialog = $('expiry-custom-dialog'), defaultDialog = $('expiry-default-dialog');
  const defaultStatus = $('expiry-default-status');
  let override = null;
  // Settings can hide the timer in this browser: then nothing is sent with an expiry.
  const enabled = () => preferences['show-expiry'] !== false;

  function storedDefault() {
    try {
      const raw = localStorage.getItem(key);
      const seconds = raw === null ? 0 : JSON.parse(raw);
      return FerryDurations.valid(seconds) ? seconds : 0;
    } catch { return 0; }
  }
  const choice = () => override ?? storedDefault();
  function describe() {
    const seconds = chooser.hidden || !$('composer').classList.contains('is-compact') ? 0 : choice();
    attach.setAttribute('aria-description', seconds ? `Message expiry: ${FerryDurations.label(seconds)}` : '');
  }
  function render() {
    const seconds = choice();
    button.classList.toggle('is-set', seconds > 0);
    value.textContent = seconds ? FerryDurations.compact(seconds) : '';
    $('choose-expiry-value').textContent = seconds ? FerryDurations.label(seconds) : 'Off';
    describe();
    button.title = seconds ? `Message expiry: ${FerryDurations.label(seconds)}` : 'Message expiry';
    for (const item of presets) item.setAttribute('aria-checked', String(Number(item.dataset.seconds) === seconds));
    customItem.setAttribute('aria-checked', String(seconds > 0 && !FerryDurations.presets.includes(seconds)));
    note.textContent = `Applies to your next send. Default: ${FerryDurations.expiryLabel(storedDefault())}.`;
  }
  function choose(seconds) {
    if (!canChoose() || !enabled() || !(seconds === 0 || FerryDurations.valid(seconds))) return;
    override = seconds; render();
  }
  function closeDialog(dialog) {
    if (dialog.open) dialog.close();
    if (!picker.closest('[hidden]') && !button.disabled) trigger().focus({preventScroll: true});
  }
  for (const item of presets) item.addEventListener('click', () => choose(Number(item.dataset.seconds)));

  const custom = createCustomDuration('expiry-custom', () => { $('expiry-custom-set').disabled = custom.value === null; });
  $('expiry-custom-fields').append(custom.element);
  customItem.addEventListener('click', () => {
    if (!canChoose() || document.querySelector('dialog[open]')) return;
    custom.set(choice());
    customDialog.showModal(); custom.focus();
  });
  $('expiry-custom-form').addEventListener('submit', event => {
    event.preventDefault();
    const seconds = custom.value;
    if (seconds === null || !customDialog.open) return;
    choose(seconds); closeDialog(customDialog);
  });
  $('expiry-custom-cancel').addEventListener('click', () => closeDialog(customDialog));

  const defaults = createDurationChoices($('expiry-default-choices'), {offLabel: "Don't expire", name: 'expiry-default',
    labelledBy: 'expiry-default-title', changed: () => { $('expiry-default-save').disabled = defaults.value === null; }});
  $('expiry-change-default').addEventListener('click', () => {
    if (!canChoose() || document.querySelector('dialog[open]')) return;
    defaults.set(storedDefault()); defaultStatus.textContent = '';
    defaultDialog.showModal(); defaults.focus();
  });
  $('expiry-default-form').addEventListener('submit', event => {
    event.preventDefault();
    const seconds = defaults.value;
    if (seconds === null || !defaultDialog.open) return;
    try {
      if (seconds) localStorage.setItem(key, JSON.stringify(seconds));
      else localStorage.removeItem(key);
    } catch {
      defaultStatus.textContent = 'This setting could not be saved in this browser.';
      return;
    }
    render(); closeDialog(defaultDialog);
  });
  $('expiry-default-cancel').addEventListener('click', () => closeDialog(defaultDialog));
  for (const dialog of [customDialog, defaultDialog]) dialog.addEventListener('cancel', event => { event.preventDefault(); closeDialog(dialog); });
  window.addEventListener('storage', event => {
    if (event.storageArea === localStorage && (event.key === null || event.key === key)) render();
  });
  render();

  return {
    open() { menu.open(); },
    get seconds() { return enabled() ? choice() : 0; },
    // Only a confirmed send of the text, or of the whole file queue, returns to the default.
    sent() { override = null; render(); },
    reset() {
      override = null; menu.close(false);
      for (const dialog of [customDialog, defaultDialog]) if (dialog.open) dialog.close();
      render();
    },
    // Hidden in the managed Agent timeline, in selection mode and when Settings turns it off.
    sync(hidden) {
      hidden ||= !enabled();
      picker.hidden = chooser.hidden = hidden;
      describe();
      if (hidden) for (const dialog of [customDialog, defaultDialog]) if (dialog.open) dialog.close();
      menu.sync();
    },
  };
}
