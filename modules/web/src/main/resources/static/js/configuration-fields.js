(() => {
  'use strict';
  function add(parent, tag, text, style) {
    const child = document.createElement(tag);
    if (style) child.className = style;
    if (text != null) child.textContent = text;
    parent.append(child);
    return child;
  }

  const words = token => String(token).replaceAll('_', ' ');

  /** The states that look alike when they are printed bare: not reported, absent and an empty text. */
  const show = value => value === undefined ? 'Not reported' : value === null ? 'Absent' :
    value === '' ? 'Empty text' : typeof value === 'string' ? '"' + value + '"' :
      typeof value === 'object' ? JSON.stringify(value) : String(value);

  function defaultText(d) {
    const value = d.default;
    if (value.kind === 'literal') return show(value.value);
    if (value.kind === 'derived') return 'Derived. ' + prose(value.rule);
    if (value.kind === 'profile') {
      return 'By profile. ' + Object.entries(value.profiles)
        .map(([name, choice]) => name + ': ' + defaultText({ default: choice })).join('; ');
    }
    return { absent: 'Absent', required: 'Required, no default' }[value.kind] || words(value.kind);
  }

  function rules(d) {
    const { min, max, min_length: shortest, max_length: longest, choices } = d.constraints;
    const unit = d.unit ? ' ' + d.unit : '';
    const texts = [];
    if (min != null) texts.push('at least ' + min + unit);
    if (max != null) texts.push('at most ' + max + unit);
    if (shortest != null) texts.push('at least ' + shortest + ' characters');
    if (longest != null) texts.push('at most ' + longest + ' characters');
    if (choices) texts.push('one of ' + choices.join(', '));
    return texts.join(', ');
  }

  const actor = name => name === 'system:import' ? 'First import' : name === 'system:upgrade' ? 'Release upgrade' :
    name.startsWith('host:') ? 'Host operator ' + name.slice(5) : name;

  /** Applies the descriptor to its control and keeps the text already in it. */
  function applyRules(row, d) {
    const { field, label } = row;
    label.textContent = d.label + (d.unit ? ' (' + d.unit + ')' : '');
    if (d.type === 'enum' || d.type === 'boolean') {
      const kept = field.value;
      field.replaceChildren();
      for (const choice of d.type === 'boolean' ? ['true', 'false'] : d.constraints.choices) add(field, 'option', choice).value = choice;
      field.value = kept;
      return;
    }
    if (d.type === 'string') return;
    for (const bound of ['min', 'max']) {
      if (d.constraints[bound] == null) field.removeAttribute(bound);
      else field.setAttribute(bound, d.constraints[bound]);
    }
  }

  const drafted = value => value == null ? '' : String(value);

  function fieldFor(parent, d, id) {
    const box = add(parent, 'div', null, 'ds-field');
    const label = add(box, 'label', null, 'ds-field-label');
    label.htmlFor = id;
    const selects = d.type === 'enum' || d.type === 'boolean';
    const field = add(box, selects ? 'select' : 'input', null, selects ? 'ds-select' : 'ds-input');
    if (!selects) field.type = d.type === 'string' ? 'text' : 'number';
    if (field.type === 'number') field.step = '1';
    field.id = id;
    field.autocomplete = 'off';
    field.dataset.key = d.key;
    return { box, label, field };
  }

  /** The typed candidate of [field], or the reason the browser can already see that it is wrong. */
  function read(field, d) {
    const text = field.value;
    if (d.type === 'boolean') return text ? { value: text === 'true' } : { problem: 'Choose a value.' };
    if (d.type === 'enum') return text ? { value: text } : { problem: 'Choose a value.' };
    const problem = 'Enter ' + (d.type === 'string' ? 'text' : 'a whole number') + (rules(d) ? ', ' + rules(d) : '') + '.';
    if (d.type === 'string') {
      const length = [...text].length;
      const { min_length: shortest = 0, max_length: longest = Infinity } = d.constraints;
      return length < shortest || length > longest ? { problem } : { value: text };
    }
    const number = Number(text);
    return !text || !field.checkValidity() || !Number.isSafeInteger(number) ? { problem } : { value: number };
  }

  // Catalog prose is plain text. Preserve code spans and escapes through emphasis removal.
  function prose(text) {
    if (!text || typeof text !== 'string') return text;
    if (!/[`\\*_\[]/.test(text)) return text;
    const literal = [];
    const put = value => '\u0000' + (literal.push(value) - 1) + '\u0000';
    const source = text.replace(/\u0000|\\([!-\/:-@\[-`{-~])|`([^`]+)`/g,
      (match, escaped, code) => put(escaped ?? code ?? match));
    let result = unwrapLinks(source);
    let previous;
    do {
      previous = result;
      result = result.replace(/(\*\*|(?<!\w)__|\*|(?<!\w)_)(?=\S)(.+?)(?<=\S)\1(?!\w)/g, '$2');
    } while (result !== previous);
    return result.replace(/\u0000(\d+)\u0000/g, (_, index) => literal[index]);
  }

  function unwrapLinks(source) {
    let result = '';
    for (let i = 0; i < source.length; i++) {
      const open = source[i] === '!' && source[i + 1] === '[' ? i + 1 : i;
      const close = source[open] === '[' && balanced(source, open, '[', ']');
      const end = close && source[close + 1] === '(' && balanced(source, close + 1, '(', ')');
      if (end) {
        result += unwrapLinks(source.slice(open + 1, close));
        i = end;
      } else result += source[i];
    }
    return result;
  }

  function balanced(text, start, left, right) {
    let depth = 0;
    for (let i = start; i < text.length; i++) {
      if (text[i] === left) depth++;
      if (text[i] === right && --depth === 0) return i;
    }
    return 0;
  }

  function facts(parent, d) {
    const list = add(parent, 'dl', null, 'tplx-kv');
    const lines = {
      category: d.category, type: words(d.type), unit: d.unit, constraints: rules(d), default: defaultText(d),
      aliases: d.aliases.join(', '), scope: words(d.scope), owner: words(d.owner), change_via: words(d.change_via),
      apply_mode: words(d.apply_mode), instructions: prose(d.instructions), dependencies: d.dependencies?.join(', '), risk: prose(d.risk)
    };
    const names = {
      category: 'Category', type: 'Type', unit: 'Unit', constraints: 'Allowed values', default: 'Default',
      aliases: 'Environment names', scope: 'Scope', owner: 'Owner', change_via: 'Changed through',
      apply_mode: 'Takes effect', instructions: 'How to change it', dependencies: 'Related settings', risk: 'Risk'
    };
    for (const [name, text] of Object.entries(lines)) {
      if (!text) continue;
      add(list, 'dt', names[name]);
      add(list, 'dd', text).dataset.fact = name;
    }
  }

  const states = { applied: 'Applied', pending: 'Pending', failed: 'Failed' };

  function startup(input) {
    if (!input) return show(undefined);
    const source = [words(input.input_kind || ''), input.alias].filter(Boolean).join(' ');
    return words(input.state) + (source ? ' from ' + source : '') + (input.state === 'observed' ? ': ' + show(input.value) : '');
  }

  function table(parent) {
    const grid = add(add(add(parent, 'div', null, 'dt-frame'), 'div', null, 'dt-viewport'), 'table', null, 'ds-table');
    const head = add(add(grid, 'thead'), 'tr');
    for (const name of ['Server', 'Status', 'Actual value', 'Source', 'Startup input', 'Revision', 'Observed at']) {
      add(head, 'th', name).setAttribute('scope', 'col');
    }
    return add(grid, 'tbody');
  }

  /** Prints what each reporting server says. A missing [status] means that nobody could be asked. */
  function report(row, key, status) {
    const readings = [];
    for (const boot of status?.instances || []) {
      if (boot.settings[key]) readings.push([boot, boot.settings[key], boot.boot_id === status.serving_boot_id]);
    }
    const managed = row.d.ui_editable || readings.length > 0;
    row.fleet.hidden = !managed && !row.reported;
    row.reported ||= managed;
    row.attention = !row.fleet.hidden && (!readings.length || readings.some(([, reading]) => reading.status !== 'applied'));
    const shown = JSON.stringify([Boolean(status), readings]);
    if (row.shown === shown) return;
    row.shown = shown;
    row.readings.replaceChildren();
    const applied = readings.filter(([, reading]) => reading.status === 'applied').length;
    const others = [...new Set(readings.map(([, reading]) => states[reading.status] || 'Unknown'))].filter(name => name !== 'Applied');
    row.summary.textContent = !readings.length ? 'Unknown. No server has reported this setting.' :
      ['Applied on ' + applied + ' of ' + readings.length + ' reporting servers', ...others].join(' · ');
    if (!readings.length) return;
    const body = table(row.readings);
    for (const [boot, reading, serving] of readings) {
      const line = add(body, 'tr');
      line.dataset.boot = boot.boot_id;
      add(line, 'td', boot.instance_id + (serving ? ' (serving this page)' : '') + ' · ' + boot.boot_id);
      add(line, 'td', (states[reading.status] || 'Unknown') + (reading.reason_code ? ': ' + words(reading.reason_code) : ''));
      const known = reading.status !== 'unknown' || reading.reason_code === 'expired';
      add(line, 'td', (reading.reason_code === 'expired' ? 'Last known ' : '') + show(known ? reading.actual : reading.actual ?? undefined));
      add(line, 'td', reading.source ? words(reading.source) : show(undefined));
      add(line, 'td', startup(reading.startup_input));
      add(line, 'td', 'Applied ' + show(boot.applied_revision) + ', attempted ' + show(boot.attempted_revision));
      add(line, 'td', boot.observed_at || show(undefined));
    }
  }

  const VALUE_ORIGINS = { default: 'Default', explicit: 'Explicit', unknown: 'Source unknown' };
  const NON_VALUE_STATES = { masked: 'Masked', set: 'Set', not_set: 'Not set', unknown: 'Unknown' };

  /** Validates one server running_values entry. Malformed, missing or unsupported rows fail closed to Unknown. */
  function runningValue(d, status) {
    const map = status?.running_values;
    if (!map || typeof map !== 'object' || Array.isArray(map) || !Object.hasOwn(map, d.key)) {
      return { state: 'unknown', label: NON_VALUE_STATES.unknown, search: null };
    }
    const entry = map[d.key];
    if (!entry || typeof entry !== 'object' || Array.isArray(entry)) {
      return { state: 'unknown', label: NON_VALUE_STATES.unknown, search: null };
    }
    const keys = Object.keys(entry);
    if (entry.state === 'value') {
      const value = entry.value;
      const scalar = typeof value === 'boolean' || typeof value === 'string' ||
        (typeof value === 'number' && Number.isFinite(value));
      if (!scalar || !Object.hasOwn(VALUE_ORIGINS, entry.origin) || keys.length !== 3) {
        return { state: 'unknown', label: NON_VALUE_STATES.unknown, search: null };
      }
      const formatted = typeof value === 'string' ? (value === '' ? 'Empty text' : value) : String(value);
      const visible = d.unit ? formatted + ' ' + d.unit : formatted;
      return { state: 'value', visible, origin: VALUE_ORIGINS[entry.origin], search: visible.toLowerCase() };
    }
    if (Object.hasOwn(NON_VALUE_STATES, entry.state) && keys.length === 1) {
      return { state: entry.state, label: NON_VALUE_STATES[entry.state], search: null };
    }
    return { state: 'unknown', label: NON_VALUE_STATES.unknown, search: null };
  }

  function renderValue(cell, result) {
    cell.replaceChildren();
    if (result.state === 'value') {
      add(cell, 'span', result.visible, 'cfg-value-main');
      add(cell, 'span', ' · ' + result.origin, 'cfg-value-origin');
    } else {
      add(cell, 'span', result.label, 'cfg-value-state');
    }
  }

  function answeringServer(head, status) {
    const bootId = typeof status?.serving_boot_id === 'string' && status.serving_boot_id ? status.serving_boot_id : null;
    if (!bootId) return { kind: 'missing' };
    const instances = Array.isArray(status?.instances) ? status.instances : [];
    const matches = instances.filter(item => item && item.boot_id === bootId &&
      (item.generation == null || item.generation === head.generation));
    if (matches.length === 0) return { kind: 'missing' };
    if (matches.length > 1) return { kind: 'ambiguous' };
    const match = matches[0];
    const entries = match.settings && typeof match.settings === 'object' ? Object.values(match.settings) : [];
    const stale = !match.observed_at || entries.some(item => item?.reason_code === 'expired');
    return { kind: stale ? 'stale' : 'fresh', match };
  }

  function fleetSummary(head, status) {
    const prefix = 'Saved revision ' + head.revision + '. ';
    const suffix = ' Only servers that report are listed.';
    const server = answeringServer(head, status);
    if (server.kind === 'missing') {
      return prefix + 'Answering server identity is unavailable; current values are unavailable.' + suffix;
    }
    if (server.kind === 'ambiguous') {
      return prefix + 'Answering server identity is ambiguous; current values are unavailable.' + suffix;
    }
    const { instance_id: id, boot_id: boot, observed_at: observed } = server.match;
    const label = (id || 'Unknown instance') + ' (' + boot + ')';
    if (server.kind === 'stale') {
      const when = observed ? ' last observed at ' + observed : ' with no observation time';
      return prefix + 'Answering server ' + label + when + ' is stale; its readings are unavailable.' + suffix;
    }
    const hasMap = status?.running_values && typeof status.running_values === 'object' && !Array.isArray(status.running_values);
    if (!hasMap) {
      return prefix + 'Values from ' + label + ' observed at ' + observed + '. Current values are unavailable from this server.' + suffix;
    }
    return prefix + 'Values from ' + label + ' observed at ' + observed + '.' + suffix;
  }

  window.ConfigurationFields = {
    prose, add, words, actor, applyRules, drafted, facts, fieldFor, read, report, show,
    runningValue, renderValue, fleetSummary
  };
})();
