(() => {
  'use strict';
  const root = document.getElementById('configuration-editor');
  if (!root) return;
  const get = id => root.querySelector('#' + id);
  const cards = new Map();
  const client = window.ConfigurationClient.create(render, unavailable);
  let state, cursor, pinned, selection;
  let busy = false;
  let frozen = false;
  let historyOrder = 0;
  const notice = text => { get('notice').textContent = text; };

  const { add, choose, fieldFor, report, show } = window.ConfigurationFields;

  function card(d, target) {
    const el = add(get('settings'), 'article', null, 'ds-card u-mb-md');
    el.dataset.key = d.key;
    add(el, 'h2', d.label, 'ds-title');
    add(el, 'code', d.key);
    const help = add(el, 'div');
    const current = add(el, 'p');
    const fleet = add(el, 'details');
    const summary = add(fleet, 'summary');
    const readings = add(fleet, 'div');
    const row = { el, help, current, fleet, summary, readings, d, target };
    if (!d.ui_editable) return row;
    const field = fieldFor(el, d, target);
    const message = add(el, 'p');
    message.id = 'feedback-' + cards.size;
    message.setAttribute('role', 'status');
    field.setAttribute('aria-describedby', message.id);
    el.append(get('actions').content.cloneNode(true));
    const [reset, restore, preview, save] = el.querySelectorAll('[data-verb]');
    Object.assign(row, { field, message, reset, restore, preview, save });
    field.addEventListener('input', () => edit(row, 'set'));
    reset.onclick = () => edit(row, 'reset');
    restore.onclick = () => edit(row, 'restore');
    preview.onclick = () => previewRow(row);
    save.onclick = () => submit(row);
    return row;
  }

  function describe(row, d) {
    row.help.replaceChildren();
    row.el.querySelector('h2').textContent = d.label;
    add(row.help, 'p', d.description);
    add(row.help, 'p', 'Example: ' + show(d.example) + ' ' + d.example_help);
    add(row.help, 'p', [d.category, d.type, d.unit, show(d.constraints), 'Default ' + show(d.default),
      d.aliases.join(', '), d.owner, d.change_via, d.apply_mode, d.instructions].filter(Boolean).join(' · '));
    if (d.dependencies?.length) add(row.help, 'p', 'Related settings: ' + d.dependencies.join(', '));
    if (d.risk) add(row.help, 'p', 'Risk: ' + d.risk);
    const link = add(row.help, 'a', 'Configuration reference');
    link.href = '/docs/configuration#' + encodeURIComponent(d.help_anchor);
  }

  function filter() {
    const search = get('query').value.trim().toLowerCase();
    const category = get('category').value;
    const mode = get('visibility').value;
    let count = 0;
    for (const { d, el, attention } of cards.values()) {
      const words = [d.key, d.label, ...d.aliases, d.description, d.example_help].join(' ').toLowerCase();
      el.hidden = (mode === 'editable' && !d.ui_editable) || (mode === 'attention' && !attention) ||
        (category && d.category !== category) || !words.includes(search);
      if (!el.hidden) count++;
    }
    get('count').textContent = count + ' of ' + cards.size + ' settings';
  }

  function render(next) {
    if (!root.isConnected || !get('settings')) return client.stop();
    const changed = !state || !window.ConfigurationClient.sameHead(state.values, next.values);
    if (state && changed) {
      clearHistory();
      for (const row of cards.values()) {
        if (row.dirty) {
          invalidate(row, 'The target changed. Compare and preview again.');
          if (row.action === 'restore') {
            row.action = 'set';
            row.revision = undefined;
          }
        }
      }
    }
    state = next;
    const categories = new Set();
    const keys = new Set();
    for (const d of state.catalog.descriptors) {
      categories.add(d.category);
      keys.add(d.key);
      const target = state.values.values[d.key];
      let row = cards.get(d.key);
      if (!row || row.d.ui_editable !== d.ui_editable || row.d.type !== d.type) {
        row?.el.remove();
        row = card(d, target);
        cards.set(d.key, row);
      }
      if (changed || !row.help.childNodes.length) describe(row, d);
      if (changed && row.field && JSON.stringify(row.d.constraints) !== JSON.stringify(d.constraints)) {
        invalidate(row, 'Rules changed. Review the constraints and preview again.');
      }
      row.d = d;
      if (row.field && !row.dirty && row.target !== target) row.field.value = target ?? '';
      row.target = target;
      const origin = state.values.origins[d.key];
      row.current.textContent = origin ? 'Saved target ' + show(target) + ' · Initial ' + show(origin.value) +
        ' · ' + origin.input_kind + ' ' + (origin.alias || '') : 'Managed via ' + d.change_via;
      report(row, d.key, state.status);
    }
    for (const [key, row] of cards) {
      if (!keys.has(key)) { row.el.remove(); cards.delete(key); }
    }
    const category = get('category');
    const selected = category.value;
    category.options.length = 1;
    categories.forEach(name => { add(category, 'option', name).value = name; });
    category.value = categories.has(selected) ? selected : '';
    get('fleet').textContent = 'Saved revision ' + state.values.revision + ' · Observations from reporting instances';
    filter();
    buttons();
    if (changed) history(false);
  }

  function invalidate(row, message) {
    row.proposal = null;
    row.message.textContent = message;
    row.save.disabled = true;
    row.field.removeAttribute('aria-invalid');
  }

  function edit(row, action) {
    row.dirty = true;
    row.action = action;
    row.field.removeAttribute('aria-invalid');
    row.revision = selection?.revision;
    invalidate(row, action === 'set' ? '' : 'Preview ' + action + ' before saving.');
  }

  function buttons() {
    const locked = busy || frozen || client.canRetry();
    get('retry').hidden = !client.canRetry();
    get('retry').disabled = busy || frozen;
    for (const row of cards.values()) {
      if (!row.field) continue;
      row.preview.disabled = row.reset.disabled = row.restore.disabled = row.field.disabled = locked;
      row.save.disabled = locked || !row.proposal;
    }
  }

  function invalid(row, message) {
    row.field.setAttribute('aria-invalid', 'true');
    row.message.textContent = message;
    row.field.focus();
  }

  async function previewRow(row) {
    if (busy || frozen || client.canRetry()) return;
    if (!row.d.ui_editable || !row.field || !state) return;
    const action = row.action || 'set';
    const change = { key: row.d.key, action };
    if (action === 'restore') change.from_revision = row.revision;
    if (action === 'set') {
      if (!row.field.checkValidity() || row.field.value === '' && row.d.type !== 'string') {
        return invalid(row, 'Enter a valid ' + row.d.type + ' within ' + show(row.d.constraints));
      }
      const draft = row.field.value;
      if (row.d.type === 'boolean') change.value = draft === 'true';
      else if (row.d.type === 'integer' || row.d.type === 'duration') {
        change.value = Number(draft);
        if (!Number.isSafeInteger(change.value)) return invalid(row, 'Enter a whole number within the displayed bounds.');
      } else change.value = draft;
    }
    const proposal = { tag: state.tag, body: JSON.stringify({ changes: [change] }) };
    busy = true;
    buttons();
    try {
      const { data } = await client.preview(proposal);
      if (!state || proposal.tag !== state.tag || cards.get(row.d.key) !== row) return;
      const diff = data.changes[0];
      row.field.removeAttribute('aria-invalid');
      row.message.textContent = action + ': ' + show(diff.before?.value) + ' → ' + show(diff.after?.value) +
        ' · ' + data.scope + ' · ' + data.effects[0].apply_mode;
      row.proposal = proposal;
      row.dirty = true;
    } catch (error) {
      unavailable(error, row);
    } finally {
      busy = false;
      buttons();
    }
  }

  let pending;
  async function submit(row) {
    if (busy || frozen) return;
    if (row && (!row.proposal || row.proposal.tag !== state?.tag)) return;
    if (row) pending = row;
    busy = true;
    buttons();
    try {
      const receipt = await client.save(row?.proposal);
      if (!state) return;
      notice('Saved revision ' + receipt.revision + (receipt.replayed ? ' · Original receipt' : ''));
      pending.dirty = false;
      pending.action = null;
      pending.target = undefined;
      invalidate(pending, '');
    } catch (error) {
      unavailable(error, pending);
    } finally {
      busy = false;
      buttons();
      if (state) await client.refresh();
    }
  }

  function unavailable(error, row) {
    if (!root.isConnected || !get('settings')) return;
    if (error.status === 401 || error.status === 403 && error.code !== 'configuration.read_only') {
      client.stop();
      state = null;
      pending = null;
      cards.clear();
      clearHistory();
      root.textContent = 'Access expired. Sign in again.';
      return;
    }
    const recovery = {
      'configuration.invalid': 'Check the proposed value and preview again.',
      'configuration.precondition_required': 'Reload the target and preview again.',
      'configuration.read_only': 'Read only. Follow the listed change instructions.',
      'configuration.revision_missing': 'The selected revision is no longer available.',
      'configuration.stale': 'The target changed. Compare your draft with the new target and preview again.',
      'configuration.command_conflict': 'Save identity conflict. Check history before trying again.',
      'configuration.incompatible': 'This version cannot save. Use a compatible server.',
      'configuration.unavailable': 'Unknown. The server cannot reach the configuration store.'
    };
    const message = recovery[error.code] || 'Unknown. Could not confirm the server response.';
    if (error.code === 'configuration.incompatible') frozen = true;
    if (!error.status || error.status >= 500) {
      get('fleet').textContent = 'Unknown · Last refresh failed';
      for (const item of cards.values()) report(item, item.d.key, null);
      filter();
    }
    if (row && !client.canRetry()) {
      invalidate(row, message);
      if (error.code === 'configuration.invalid') invalid(row, message + ' ' + (error.details?.reason || ''));
    }
    if (error.status === 412 || error.status === 428) {
      clearHistory();
      for (const entry of cards.values()) if (entry.field) invalidate(entry, message);
      client.refresh();
    }
    notice(message + (error.correlation ? ' · Reference ' + error.correlation : ''));
    buttons();
  }

  function clearHistory() {
    ++historyOrder;
    cursor = null;
    pinned = null;
    selection = null;
    get('comparison').replaceChildren();
    get('revisions').replaceChildren();
    get('more').hidden = true;
    for (const row of cards.values()) {
      row.editor?.remove();
      row.editor = null;
      if (row.restore) row.restore.hidden = true;
    }
  }

  async function history(older) {
    if (!older) clearHistory();
    const order = ++historyOrder;
    try {
      const { data } = await client.history(cursor);
      if (order !== historyOrder) return;
      if (!window.ConfigurationClient.sameHead(state.values, data)) {
        clearHistory();
        notice('History changed. Reload history.');
        return client.refresh();
      }
      pinned = data;
      for (const item of data.items) {
        const li = add(get('revisions'), 'li');
        add(li, 'span', [item.saved_at, item.actor, item.action].join(' · '));
        const button = add(li, 'button', 'Compare revision ' + item.revision, 'ds-button');
        button.type = 'button';
        button.onclick = () => compare(item.revision);
        for (const change of item.changes) {
          const row = cards.get(change.key);
          if (row && !row.editor) {
            row.editor = add(row.el, 'p', 'Last change: ' + item.actor + ' · ' + item.saved_at);
          }
          add(li, 'div', change.key + ': ' + show(change.before?.value) + ' → ' + show(change.after?.value));
        }
      }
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
      if (order !== historyOrder || !pinned || data.generation !== pinned.generation) return;
      selection = data;
      const comparison = get('comparison');
      comparison.replaceChildren();
      add(comparison, 'h3', 'Revision ' + revision + ' compared with ' + state.values.revision);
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
  get('history').onclick = () => history(false);
  get('more').onclick = () => history(true);
  get('query').oninput = get('category').onchange = get('visibility').onchange = filter;
  get('clear').onclick = () => {
    get('query').value = get('category').value = '';
    get('visibility').value = 'all';
    filter();
  };
  window.addEventListener('pagehide', client.stop, { once: true });
  window.addEventListener('pageshow', event => { if (event.persisted) window.location.reload(); });
  client.start();
})();
