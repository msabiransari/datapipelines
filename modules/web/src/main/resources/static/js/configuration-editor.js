(() => {
  'use strict';
  const root = document.getElementById('configuration-editor');
  if (!root) return;
  const get = id => root.querySelector('#' + id);
  const {
    prose, add, words, actor, applyRules, drafted, facts, fieldFor, read, report, show,
    runningValue, renderValue, fleetSummary
  } = window.ConfigurationFields;
  const { sameHead } = window.ConfigurationClient;
  const COLLAPSE_AFTER = 5;
  const cards = new Map();
  let active;
  const client = window.ConfigurationClient.create(
    render, error => unavailable(error, null, true), accessExpired, () => root.isConnected);
  let lastOrder, state, cursor, pinned, selection, pending;
  let busy = false;
  let frozen = false;
  let historyOrder = 0;
  let sequence = 0;
  const notice = text => { get('notice').textContent = text; };
  const locked = () => !state || busy || frozen || client.canRetry();

  /** A locked button keeps the keyboard focus, which the disabled attribute would drop. */
  const lock = (button, off) => button.setAttribute('aria-disabled', String(Boolean(off)));

  // Keep the controls and their validation state by key, with just the selected article mounted.
  function open(row) {
    if (!state || cards.get(row.d.key) !== row) return;
    active?.link.setAttribute('aria-expanded', 'false');
    active = row;
    row.link.setAttribute('aria-expanded', 'true');
    get('detail').replaceChildren(row.el);
    get('panel').hidden = false;
    get('panel').scrollTop = 0;
    row.title.focus();
  }

  function close() {
    active?.link.setAttribute('aria-expanded', 'false');
    get('panel').hidden = true;
    get('detail').replaceChildren();
    (active && !active.line.hidden && active.line.isConnected ? active.link : get('query')).focus();
    active = null;
  }

  function tab(history) {
    get('timeline').hidden = !history;
    get('inventory').hidden = history;
    for (const name of ['history', 'settings']) {
      const selected = (name === 'history') === history;
      const button = get(name + '-tab');
      button.setAttribute('aria-selected', String(selected));
      button.tabIndex = selected ? 0 : -1;
      if (selected) button.focus();
    }
  }

  function card(d) {
    const line = add(get('entries'), 'tr');
    line.dataset.key = d.key;
    const setting = add(line, 'td');
    const label = add(setting, 'span');
    add(setting, 'code', d.key);
    const category = add(line, 'td');
    const via = add(line, 'td');
    const valueCell = add(line, 'td', null, 'cfg-value-cell');
    const action = add(line, 'td');
    const link = add(action, 'a', d.ui_editable ? 'Edit' : 'View');
    link.href = '#panel';
    link.onkeydown = event => {
      if (!['ArrowDown', 'ArrowUp'].includes(event.key)) return;
      event.preventDefault();
      const step = event.key === 'ArrowDown' ? 'nextElementSibling' : 'previousElementSibling';
      let next = line[step];
      while (next?.hidden) next = next[step];
      next?.querySelector('a').focus();
    };
    link.setAttribute('aria-controls', 'panel');
    const marker = add(action, 'span');
    const el = document.createElement('article');
    el.className = 'ds-card';
    el.dataset.key = d.key;
    const id = 'setting-' + ++sequence;
    const title = add(el, 'h3', null, 'ds-title');
    title.tabIndex = -1;
    el.setAttribute('aria-labelledby', id + '-title');
    title.id = id + '-title';
    add(el, 'code', d.key);
    const help = add(el, 'div');
    help.id = id + '-help';
    const current = add(el, 'p');
    const editor = add(el, 'p');
    const fleet = add(el, 'details');
    const summary = add(fleet, 'summary');
    const readings = add(fleet, 'div');
    const row = {
      line, settingLabel: label, category, via, valueCell, link, marker, el, title, help, current, editor, fleet, summary,
      readings, d, edits: 0, valueSearch: null
    };
    link.onclick = event => {
      event.preventDefault();
      open(row);
    };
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
    restore.onclick = () => locked() || !selection || row.restore.hidden || edit(row, 'restore', selection.values[row.d.key]);
    preview.onclick = () => previewRow(row);
    save.onclick = () => submit(row);
    return row;
  }

  function describe(row, d) {
    row.title.textContent = row.settingLabel.textContent = d.label;
    row.category.textContent = d.category;
    row.via.textContent = words(d.change_via);
    row.link.setAttribute('aria-label', row.link.textContent + ' ' + d.label + ' (' + d.key + ')');
    row.text = [d.key, d.label, ...d.aliases, d.description, d.example_help, prose(d.description), prose(d.example_help)]
      .join(' ').toLowerCase();
    row.help.replaceChildren();
    add(row.help, 'p', prose(d.description));
    add(row.help, 'p', 'Example: ' + show(d.example) + '. ' + prose(d.example_help));
    facts(row.help, d);
    const link = add(row.help, 'a', 'Configuration reference');
    link.href = '/docs/configuration#' + encodeURIComponent(d.help_anchor);
    if (row.field) applyRules(row, d);
  }

  function mark(row) {
    const text = row.dirty ? ' · Draft' : row.attention ? ' · Needs attention' : '';
    if (row.marker.textContent !== text) row.marker.textContent = text;
  }

  function showValue(row, status) {
    const result = runningValue(row.d, status);
    row.valueSearch = result.search;
    const signature = JSON.stringify(result);
    if (row.valueShown === signature) return;
    row.valueShown = signature;
    renderValue(row.valueCell, result);
  }

  function filter() {
    const search = get('query').value.trim().toLowerCase();
    const category = get('category').value;
    const via = get('via').value;
    const valueQuery = get('value-filter').value.trim().toLowerCase();
    const mode = get('visibility').value;
    let count = 0;
    for (const { d, line, attention, text, valueSearch } of cards.values()) {
      line.hidden = Boolean(mode === 'editable' && !d.ui_editable || mode === 'readonly' && d.ui_editable ||
        mode === 'attention' && !attention || via && via !== d.change_via ||
        category && d.category !== category || !text.includes(search) ||
        valueQuery && (valueSearch == null || !valueSearch.includes(valueQuery)));
      if (!line.hidden) count++;
    }
    get('empty').hidden = count !== 0;
    const result = count + ' of ' + cards.size + ' settings';
    if (get('count').textContent !== result) get('count').textContent = result;
  }

  function choices(id, names, format) {
    const select = get(id);
    const options = [...names].sort();
    const signature = JSON.stringify(options);
    if (select.dataset.names === signature) return;
    select.dataset.names = signature;
    const selected = select.value;
    select.options.length = 1;
    for (const name of options) add(select, 'option', format(name)).value = name;
    select.value = names.has(selected) ? selected : '';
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

  function renderRow(d, notices) {
    let row = cards.get(d.key);
    const obsolete = row && (row.d.ui_editable !== d.ui_editable || row.d.type !== d.type);
    if (!row || obsolete) {
      if (row === active) close();
      row?.line.remove();
      if (row?.dirty) notices.push(d.key + ' changed. The obsolete draft cannot be submitted.');
      row = card(d);
      cards.set(d.key, row);
    }
    const definition = JSON.stringify(d);
    if (row.definition !== definition) {
      describe(row, d);
      if (row.definition && row.field) {
        row.edits++;
        if (row.action === 'restore') Object.assign(row, { action: 'set', revision: undefined });
        invalidate(row, 'The definition changed. Review it and preview again.');
      }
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
    showValue(row, state.status);
    report(row, d.key, state.status);
    mark(row);
  }

  function render(next) {
    const changed = !state || !sameHead(state.values, next.values);
    const retagged = state && !changed && state.tag !== next.tag;
    if (state && changed) headChanged(next);
    if (retagged) {
      for (const row of cards.values()) if (row.proposal) invalidate(row, 'The saved tag changed. Preview again.');
    }
    state = next;
    const notices = [];
    const keys = new Set();
    const categories = new Set();
    const paths = new Set();
    const descriptors = state.catalog.descriptors;
    const signature = JSON.stringify(descriptors.map(d => [d.key, d.ui_editable, d.label]));
    const entries = get('entries');
    const reorder = lastOrder !== signature;
    for (const d of descriptors) {
      keys.add(d.key);
      categories.add(d.category);
      paths.add(d.change_via);
      renderRow(d, notices);
    }
    for (const [key, row] of cards) {
      if (!keys.has(key)) {
        if (row === active) close();
        row.line.remove();
        cards.delete(key);
        notices.push(key + ' disappeared.' + (row.dirty ? ' Its previous draft cannot be submitted.' : ''));
      }
    }
    if (notices.length) notice(notices.join(' '));
    if (reorder) {
      lastOrder = signature;
      const ordered = [...cards.values()].sort((left, right) =>
        Number(right.d.ui_editable) - Number(left.d.ui_editable) ||
        left.d.label.localeCompare(right.d.label) || left.d.key.localeCompare(right.d.key));
      entries.replaceChildren(...ordered.map(row => row.line));
    }
    choices('category', categories, name => name);
    choices('via', paths, words);
    fleet(fleetSummary(state.values, state.status));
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
    mark(row);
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
    if (active === row) row.field.focus();
  }

  function proposed(row) {
    const action = row.action || 'set';
    if (action === 'reset') return { key: row.d.key, action };
    if (action === 'restore') return { key: row.d.key, action, from_revision: row.revision };
    const { value, problem } = read(row.field, row.d);
    return problem ? { problem } : { key: row.d.key, action, value };
  }

  async function previewRow(row) {
    if (locked() || cards.get(row.d.key) !== row) return;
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
      invalidate(row, 'Preview of ' + change.action + ': ' + side(diff.before) + ' → ' + side(diff.after) +
        '. Scope ' + words(data.scope) + ', takes effect at ' + words(data.effects[0].apply_mode) + '.');
      row.proposal = proposal;
      row.dirty = true;
      mark(row);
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
      if (cards.get(row.d.key) !== row || !row.proposal || row.proposal.tag !== state?.tag) return;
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
        saved.marker.textContent = '';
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
  let expired = false;
  function accessExpired() {
    if (expired) return;
    expired = true;
    clearHistory();
    state = null;
    pending = null;
    cards.clear();
    active = null;
    lastOrder = undefined;
    root.replaceChildren();
    add(root, 'p', 'Access expired. Sign in again.').setAttribute('role', 'alert');
  }

  function unknown() {
    fleet('Unknown. The last refresh failed. Answering server and current values are unavailable.');
    for (const item of cards.values()) {
      showValue(item, null);
      report(item, item.d.key, null);
    }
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
      ' Changed through ' + words(row.d.change_via) + '. ' + (prose(row.d.instructions) || '') : ''));
  }

  /** A failed [poll] waits for the next one. Asking again at once could loop on the same answer. */
  function unavailable(error, row, poll) {
    if (client.ended()) return;
    const message = recovery[error.code] || 'Unknown. Could not confirm the server response.';
    if (error.code === 'configuration.incompatible') frozen = true;
    if (!error.status || error.status >= 500) unknown();
    if (row && !client.canRetry() && cards.get(row.d.key) === row) explain(row, error, message);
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
    const comparison = get('comparison');
    const timeline = get('timeline');
    const more = get('more');
    comparison?.replaceChildren();
    if (comparison && timeline) timeline.append(comparison);
    get('revisions')?.replaceChildren();
    if (more) more.hidden = true;
    for (const row of cards.values()) {
      row.editor.textContent = '';
      if (row.restore) row.restore.hidden = true;
    }
  }

  function side(entry) {
    if (entry == null) return 'Not present';
    return Object.hasOwn(entry, 'value') ? show(entry.value) : 'Version ' + entry.version;
  }

  function onlyDefinition({ before, after }) {
    return before && after && before.version !== after.version && Object.hasOwn(before, 'value') === Object.hasOwn(after, 'value') &&
      JSON.stringify(before.value) === JSON.stringify(after.value);
  }

  function valueList(parent, count, label) {
    if (count <= COLLAPSE_AFTER) return parent;
    const list = add(parent, 'details');
    add(list, 'summary', count + ' ' + label);
    return list;
  }

  function revisionItem(item) {
    const li = add(get('revisions'), 'li');
    add(li, 'span', 'Revision ' + item.revision + ' · ' + item.saved_at + ' · ' + actor(item.actor) + ' · ' + words(item.action) + ' ');
    const button = add(li, 'button', 'Compare revision ' + item.revision, 'ds-button');
    button.type = 'button';
    button.onclick = () => compare(item.revision, button);
    const definitions = item.changes.filter(onlyDefinition);
    if (definitions.length) {
      const list = add(li, 'details');
      add(list, 'summary', definitions.length + (definitions.length === 1 ? ' definition change' : ' definition changes'));
      for (const { key, before, after } of definitions) {
        add(list, 'div', key + ': version ' + before.version + ' → ' + after.version);
      }
    }
    for (const change of item.changes) {
      const row = cards.get(change.key);
      if (row && !row.editor.textContent) row.editor.textContent = 'Last changed by ' + actor(item.actor) + ' at ' + item.saved_at;
    }
    const values = item.changes.filter(change => !onlyDefinition(change));
    const list = valueList(li, values.length, 'value changes');
    for (const change of values) {
      add(list, 'div', change.key + ': ' + side(change.before) + ' → ' + side(change.after));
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

  async function compare(revision, button) {
    if (!state || !pinned || !button.isConnected) return;
    const order = ++historyOrder;
    selection = null;
    get('comparison').replaceChildren();
    for (const row of cards.values()) if (row.restore) row.restore.hidden = true;
    try {
      const { data } = await client.detail(revision);
      if (order !== historyOrder || !state || !pinned || data.generation !== pinned.generation || data.revision !== revision) return;
      selection = data;
      const comparison = get('comparison');
      comparison.replaceChildren();
      button.after(comparison);
      const title = add(comparison, 'h3', 'Revision ' + revision + ' compared with revision ' + state.values.revision);
      title.tabIndex = -1;
      const differences = [];
      const current = state.values.values;
      for (const key of new Set([...Object.keys(data.values), ...Object.keys(current)])) {
        const present = Object.hasOwn(data.values, key);
        const saved = Object.hasOwn(current, key);
        const row = cards.get(key);
        if (row?.restore) row.restore.hidden = !present || !saved;
        if (present === saved && JSON.stringify(data.values[key]) === JSON.stringify(current[key])) continue;
        differences.push({ key, present, saved, row });
      }
      const list = valueList(comparison, differences.length, 'value differences');
      for (const { key, present, saved, row } of differences) {
        const line = add(list, 'p', key + ': ' + (present ? show(data.values[key]) : 'Not present') +
          ' → ' + (saved ? show(current[key]) : 'Not present'));
        if (row?.restore && !row.restore.hidden) {
          const back = add(line, 'button', 'Review undo for ' + key, 'ds-button');
          back.type = 'button';
          back.onclick = () => {
            if (selection !== data) return;
            tab(false);
            open(row);
            row.restore.focus();
          };
        }
      }
      if (!differences.length) add(comparison, 'p', 'No saved value differences.');
      title.focus();
      title.scrollIntoView({ block: 'center' });
    } catch (error) {
      if (order === historyOrder) unavailable(error);
    }
  }

  get('close').onclick = close;
  root.addEventListener('keydown', event => {
    if (event.key === 'Escape' && active && !get('inventory').hidden) {
      event.preventDefault();
      close();
    }
  });
  for (const name of ['settings', 'history']) {
    const button = get(name + '-tab');
    button.onclick = () => tab(name === 'history');
    button.onkeydown = event => {
      if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return;
      event.preventDefault();
      tab(event.key === 'End' || event.key !== 'Home' && name === 'settings');
    };
  }
  get('retry').onclick = () => submit();
  get('history').onclick = () => state && history(false);
  get('more').onclick = () => history(true);
  get('query').oninput = get('category').onchange = get('via').onchange =
    get('value-filter').oninput = get('visibility').onchange = filter;
  get('clear').onclick = () => {
    get('query').value = get('category').value = get('via').value = get('value-filter').value = '';
    get('visibility').value = 'all';
    filter();
    get('query').focus();
  };
  const leave = event => {
    window.removeEventListener('pagehide', leave);
    if (expired || !event?.persisted) window.removeEventListener('pageshow', reload);
    client.stop();
    accessExpired();
  };
  window.addEventListener('pagehide', leave, { once: true });
  const reload = event => { if (event.persisted) window.location.reload(); };
  window.addEventListener('pageshow', reload);
  /* A boosted link or Back replaces this region inside the same document, without a pagehide. */
  root.addEventListener('htmx:beforeCleanupElement', event => {
    if (event.target !== root) return;
    leave();
  });
  client.start();
})();
