(() => {
  'use strict';
  const root = document.getElementById('configuration-editor');
  if (!root) return;
  const get = id => root.querySelector('#' + id);
  const { add, words, actor, applyRules, drafted, facts, fieldFor, read, report, show } = window.ConfigurationFields;
  const { sameHead } = window.ConfigurationClient;
  const cards = new Map();
  const groups = new Map();
  const client = window.ConfigurationClient.create(
    render, error => unavailable(error, null, true), accessExpired, () => root.isConnected);
  let state, cursor, pinned, selection, pending;
  let busy = false;
  let frozen = false;
  let historyOrder = 0;
  let sequence = 0;
  const notice = text => { get('notice').textContent = text; };
  const locked = () => !state || busy || frozen || client.canRetry();

  /** A locked button keeps the keyboard focus, which the disabled attribute would drop. */
  const lock = (button, off) => button.setAttribute('aria-disabled', String(Boolean(off)));

  function group(name) {
    if (!groups.has(name)) {
      const el = add(get('settings'), 'section');
      add(el, 'h2', name, 'ds-title');
      groups.set(name, el);
    }
    return groups.get(name);
  }

  function card(d) {
    const el = add(group(d.category), 'article', null, 'ds-card u-mb-md');
    el.dataset.key = d.key;
    const id = 'setting-' + ++sequence;
    const title = add(el, 'h3', null, 'ds-title');
    add(el, 'code', d.key);
    const help = add(el, 'div');
    help.id = id + '-help';
    const current = add(el, 'p');
    const editor = add(el, 'p');
    const fleet = add(el, 'details');
    const summary = add(fleet, 'summary');
    const readings = add(fleet, 'div');
    const row = { el, title, help, current, editor, fleet, summary, readings, d, edits: 0 };
    if (!d.ui_editable) return row;
    Object.assign(row, fieldFor(el, d, id));
    const message = add(row.box, 'p', null, 'ds-field-help');
    message.id = id + '-message';
    message.setAttribute('role', 'status');
    row.field.setAttribute('aria-describedby', message.id + ' ' + help.id);
    el.append(get('actions').content.cloneNode(true));
    const [reset, restore, preview, save] = el.querySelectorAll('[data-verb]');
    Object.assign(row, { message, reset, restore, preview, save });
    row.field.addEventListener('input', () => edit(row, 'set'));
    reset.onclick = () => locked() || edit(row, 'reset', state.values.origins[row.d.key]?.value);
    restore.onclick = () => locked() || !selection || edit(row, 'restore', selection.values[row.d.key]);
    preview.onclick = () => previewRow(row);
    save.onclick = () => submit(row);
    return row;
  }

  function describe(row, d) {
    row.title.textContent = d.label;
    row.help.replaceChildren();
    add(row.help, 'p', d.description);
    add(row.help, 'p', 'Example: ' + show(d.example) + '. ' + d.example_help);
    facts(row.help, d);
    const link = add(row.help, 'a', 'Configuration reference');
    link.href = '/docs/configuration#' + encodeURIComponent(d.help_anchor);
    if (row.field) applyRules(row, d);
  }

  function filter() {
    const search = get('query').value.trim().toLowerCase();
    const category = get('category').value;
    const mode = get('visibility').value;
    const filled = new Set();
    let count = 0;
    for (const { d, el, attention } of cards.values()) {
      const text = [d.key, d.label, ...d.aliases, d.description, d.example_help].join(' ').toLowerCase();
      el.hidden = Boolean(mode === 'editable' && !d.ui_editable || mode === 'attention' && !attention ||
        category && d.category !== category || !text.includes(search));
      if (el.hidden) continue;
      filled.add(d.category);
      count++;
    }
    for (const [name, el] of groups) el.hidden = !filled.has(name);
    const text = count + ' of ' + cards.size + ' settings';
    if (get('count').textContent !== text) get('count').textContent = text;
  }

  /** Keeps every candidate. Only an undo names a revision, and a new generation has none of the old ones. */
  function headChanged(next) {
    const replaced = state.values.generation !== next.values.generation;
    clearHistory();
    for (const row of cards.values()) {
      if (!row.dirty) continue;
      invalidate(row, 'The saved target changed. Compare your draft with it and preview again.');
      if (replaced) Object.assign(row, { action: 'set', revision: undefined });
    }
  }

  function renderRow(d) {
    let row = cards.get(d.key);
    if (!row || row.d.ui_editable !== d.ui_editable || row.d.type !== d.type || row.d.category !== d.category) {
      row?.el.remove();
      row = card(d);
      cards.set(d.key, row);
    }
    const definition = JSON.stringify(d);
    if (row.definition !== definition) {
      describe(row, d);
      if (row.definition && row.dirty) invalidate(row, 'The definition changed. Review it and preview again.');
      row.definition = definition;
      row.d = d;
    }
    const target = state.values.values[d.key];
    const origin = state.values.origins[d.key];
    if (row.field && !row.dirty && row.field.value !== drafted(target)) row.field.value = drafted(target);
    row.target = target;
    const text = origin ? 'Saved target ' + show(target) + ' · Initial value ' + show(origin.value) + ' from ' +
      words(origin.input_kind) + (origin.alias ? ' ' + origin.alias : '') :
      (d.owner === 'database' ? 'Its value is not shown.' : 'Not stored here.') + ' Changed through ' + words(d.change_via) + '.';
    if (row.current.textContent !== text) row.current.textContent = text;
    report(row, d.key, state.status);
  }

  function render(next) {
    const changed = !state || !sameHead(state.values, next.values);
    if (state && changed) headChanged(next);
    state = next;
    const keys = new Set();
    const categories = new Set();
    for (const d of state.catalog.descriptors) {
      keys.add(d.key);
      categories.add(d.category);
      renderRow(d);
    }
    for (const [key, row] of cards) {
      if (!keys.has(key)) { row.el.remove(); cards.delete(key); }
    }
    const category = get('category');
    if (category.dataset.names !== JSON.stringify([...categories])) {
      const selected = category.value;
      category.dataset.names = JSON.stringify([...categories]);
      category.options.length = 1;
      categories.forEach(name => { add(category, 'option', name).value = name; });
      category.value = categories.has(selected) ? selected : '';
    }
    fleet('Saved revision ' + state.values.revision + '. Only servers that report are listed.');
    filter();
    buttons();
    if (changed) history(false);
  }

  function fleet(text) {
    if (get('fleet').textContent !== text) get('fleet').textContent = text;
  }

  function invalidate(row, message) {
    row.proposal = null;
    row.message.className = 'ds-field-help';
    row.message.textContent = message;
    row.field.removeAttribute('aria-invalid');
    lock(row.save, true);
  }

  function edit(row, action, value) {
    row.edits++;
    row.dirty = true;
    row.action = action;
    row.revision = action === 'restore' ? selection.revision : undefined;
    if (action === 'set') return invalidate(row, '');
    row.field.value = drafted(value);
    invalidate(row, (action === 'reset' ? 'Reset to the initial value ' : 'Undo to revision ' + row.revision + ' with ') +
      show(value) + '. Preview it before saving.');
  }

  function buttons() {
    const off = locked();
    const retry = get('retry');
    if (!retry) return;
    const focused = document.activeElement === retry;
    retry.hidden = !client.canRetry();
    lock(retry, busy || frozen);
    if (retry.hidden && focused) pending?.row.field.focus();
    for (const row of cards.values()) {
      if (!row.field) continue;
      for (const button of [row.preview, row.reset, row.restore]) lock(button, off);
      lock(row.save, off || !row.proposal);
      row.field.disabled = frozen;
    }
  }

  function invalid(row, message) {
    invalidate(row, message);
    row.message.className = 'ds-field-error';
    row.field.setAttribute('aria-invalid', 'true');
    row.field.focus();
  }

  function proposed(row) {
    const action = row.action || 'set';
    if (action === 'reset') return { key: row.d.key, action };
    if (action === 'restore') return { key: row.d.key, action, from_revision: row.revision };
    const { value, problem } = read(row.field, row.d);
    return problem ? { problem } : { key: row.d.key, action, value };
  }

  async function previewRow(row) {
    if (locked()) return;
    const change = proposed(row);
    if (change.problem) return invalid(row, change.problem);
    const proposal = { tag: state.tag, body: JSON.stringify({ changes: [change] }), edits: row.edits };
    busy = true;
    buttons();
    try {
      const { data } = await client.preview(proposal);
      if (!state || proposal.tag !== state.tag || cards.get(row.d.key) !== row) return;
      if (proposal.edits !== row.edits) return invalidate(row, 'You edited the value during the preview. Preview again.');
      const diff = data.changes[0];
      invalidate(row, 'Preview of ' + change.action + ': ' + show(diff.before?.value) + ' → ' + show(diff.after?.value) +
        '. Scope ' + words(data.scope) + ', takes effect at ' + words(data.effects[0].apply_mode) + '.');
      row.proposal = proposal;
      row.dirty = true;
    } catch (error) {
      unavailable(error, row);
    } finally {
      busy = false;
      buttons();
    }
  }

  /** Without a [row] it repeats the uncertain save, whose identity and body the client kept. */
  async function submit(row) {
    if (busy || frozen || (row ? client.canRetry() : !client.canRetry())) return;
    if (row) {
      if (!row.proposal || row.proposal.tag !== state?.tag) return;
      pending = { row, edits: row.proposal.edits };
    }
    busy = true;
    buttons();
    try {
      const receipt = await client.save(row?.proposal);
      if (!state) return;
      notice('Saved revision ' + receipt.revision + (receipt.replayed ? '. This is the original receipt.' : '.'));
      const saved = pending.row;
      if (saved.edits === pending.edits) {
        Object.assign(saved, { dirty: false, action: null, revision: undefined });
        invalidate(saved, '');
      } else {
        invalidate(saved, 'Your later edit is not saved. Preview it.');
      }
    } catch (error) {
      unavailable(error, pending?.row);
    }
    if (state) await client.refresh();
    busy = false;
    if (state) buttons();
  }

  const recovery = {
    'configuration.invalid': 'Check the proposed value and preview again.',
    'configuration.precondition_required': 'Reload the target and preview again.',
    'configuration.read_only': 'Read only. Follow the listed change instructions.',
    'configuration.revision_missing': 'The selected revision is no longer available. Load the history and choose another.',
    'configuration.stale': 'The target changed. Compare your draft with the new target and preview again.',
    'configuration.command_conflict': 'This save conflicts with an earlier one and was not accepted. Check history before trying again.',
    'configuration.incompatible': 'This version cannot save. Use a compatible server.',
    'configuration.unavailable': 'Unknown. The server cannot reach the configuration store.'
  };

  /** The client has already stopped for good. This drops everything it showed, whoever asked for the denied answer. */
  function accessExpired() {
    clearHistory();
    state = null;
    pending = null;
    cards.clear();
    groups.clear();
    root.replaceChildren();
    add(root, 'p', 'Access expired. Sign in again.').setAttribute('role', 'alert');
  }

  function unknown() {
    fleet('Unknown. The last refresh failed.');
    for (const item of cards.values()) report(item, item.d.key, null);
    filter();
  }

  function explain(row, error, message) {
    if (error.code === 'configuration.invalid') {
      const field = error.details?.fields?.find(item => item.key === row.d.key);
      const reason = field?.reason || error.details?.reason;
      return invalid(row, message + (reason === 'no_change' ? ' It equals the saved target.' : reason ? ' Reason: ' + words(reason) + '.' : ''));
    }
    if (error.code === 'configuration.revision_missing') Object.assign(row, { action: 'set', revision: undefined });
    invalidate(row, message + (error.code === 'configuration.read_only' ?
      ' Changed through ' + words(row.d.change_via) + '. ' + (row.d.instructions || '') : ''));
  }

  /** A failed [poll] waits for the next one. Asking again at once could loop on the same answer. */
  function unavailable(error, row, poll) {
    if (client.ended()) return;
    const message = recovery[error.code] || 'Unknown. Could not confirm the server response.';
    if (error.code === 'configuration.incompatible') frozen = true;
    if (!error.status || error.status >= 500) unknown();
    if (row && !client.canRetry()) explain(row, error, message);
    if (!poll && (error.status === 412 || error.status === 428)) {
      for (const entry of cards.values()) if (entry.dirty) invalidate(entry, message);
    }
    if (!poll && [403, 404, 412, 428].includes(error.status)) client.refresh();
    notice(message + (error.correlation ? ' Reference ' + error.correlation : ''));
    buttons();
  }

  function clearHistory() {
    ++historyOrder;
    cursor = pinned = selection = null;
    get('comparison').replaceChildren();
    get('revisions').replaceChildren();
    get('more').hidden = true;
    for (const row of cards.values()) {
      row.editor.textContent = '';
      if (row.restore) row.restore.hidden = true;
    }
  }

  function revisionItem(item) {
    const li = add(get('revisions'), 'li');
    add(li, 'span', 'Revision ' + item.revision + ' · ' + item.saved_at + ' · ' + actor(item.actor) + ' · ' + words(item.action) + ' ');
    const button = add(li, 'button', 'Compare revision ' + item.revision, 'ds-button');
    button.type = 'button';
    button.onclick = () => compare(item.revision);
    for (const change of item.changes) {
      const row = cards.get(change.key);
      if (row && !row.editor.textContent) row.editor.textContent = 'Last changed by ' + actor(item.actor) + ' at ' + item.saved_at;
      add(li, 'div', change.key + ': ' + show(change.before?.value) + ' → ' + show(change.after?.value));
    }
  }

  async function history(older) {
    if (!older) clearHistory();
    const order = ++historyOrder;
    try {
      const { data } = await client.history(cursor);
      if (order !== historyOrder || !state) return;
      if (!sameHead(state.values, data)) {
        clearHistory();
        notice('History changed. Reload history.');
        return client.refresh();
      }
      pinned = data;
      data.items.forEach(revisionItem);
      cursor = data.next_cursor;
      get('more').hidden = !cursor;
    } catch (error) {
      if (order === historyOrder) unavailable(error);
    }
  }

  async function compare(revision) {
    const order = ++historyOrder;
    try {
      const { data } = await client.detail(revision);
      if (order !== historyOrder || !state || !pinned || data.generation !== pinned.generation) return;
      selection = data;
      const comparison = get('comparison');
      comparison.replaceChildren();
      add(comparison, 'h3', 'Revision ' + revision + ' compared with revision ' + state.values.revision);
      for (const [key, row] of cards) {
        const present = Object.hasOwn(data.values, key);
        if (row.restore) row.restore.hidden = !present;
        if (present) add(comparison, 'p', key + ': ' + show(data.values[key]) + ' → ' + show(row.target));
      }
    } catch (error) {
      if (order === historyOrder) unavailable(error);
    }
  }

  get('retry').onclick = () => submit();
  get('history').onclick = () => state && history(false);
  get('more').onclick = () => history(true);
  get('query').oninput = get('category').onchange = get('visibility').onchange = filter;
  get('clear').onclick = () => {
    get('query').value = get('category').value = '';
    get('visibility').value = 'all';
    filter();
  };
  window.addEventListener('pagehide', client.stop, { once: true });
  const reload = event => { if (event.persisted) window.location.reload(); };
  window.addEventListener('pageshow', reload);
  /* A boosted link or Back replaces this region inside the same document, without a pagehide. */
  root.addEventListener('htmx:beforeCleanupElement', event => {
    if (event.target !== root) return;
    client.stop();
    window.removeEventListener('pagehide', client.stop);
    window.removeEventListener('pageshow', reload);
  });
  client.start();
})();
