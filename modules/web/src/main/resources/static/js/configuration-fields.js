(() => {
  'use strict';
  function add(parent, tag, text, style) {
    const child = document.createElement(tag);
    if (style) child.className = style;
    if (text != null) child.textContent = text;
    parent.append(child);
    return child;
  }

  function choose(parent, choices) {
    const select = add(parent, 'select', null, 'ds-select');
    for (const choice of choices) add(select, 'option', choice).value = choice;
    return select;
  }

  function fieldFor(parent, d, target) {
    const label = add(parent, 'label', d.label + (d.unit ? ' (' + d.unit + ')' : ''));
    let field;
    if (d.type === 'enum' || d.type === 'boolean') {
      field = choose(label, d.type === 'boolean' ? ['true', 'false'] : d.constraints.choices);
    } else {
      field = add(label, 'input', null, 'ds-input');
      field.type = d.type === 'string' ? 'text' : 'number';
      if (field.type === 'number') field.step = '1';
      for (const [key, attribute] of Object.entries({min: 'min', max: 'max', min_length: 'minlength', max_length: 'maxlength'})) {
        if (d.constraints[key] != null) field.setAttribute(attribute, d.constraints[key]);
      }
    }
    field.autocomplete = 'off';
    field.value = target ?? '';
    field.dataset.key = d.key;
    return field;
  }

  const show = value => value === undefined ? 'Not reported' : value === null ? 'Absent' :
    JSON.stringify(value);

  function report(row, key, status) {
    const results = [];
    row.readings.replaceChildren();
    for (const boot of status?.instances || []) {
      const reading = boot.settings[key];
      if (!reading) continue;
      const label = { applied: 'Applied', pending: 'Pending', failed: 'Failed' }[reading.status] || 'Unknown';
      const source = reading.reason_code === 'expired' ? 'Last known' : 'Actual';
      const instance = boot.boot_id === status.serving_boot_id ? 'Serving instance' : 'Instance';
      results.push(label);
      add(row.readings, 'p', [instance, boot.instance_id, boot.boot_id, label, reading.reason_code,
        source + ' ' + show(reading.actual), reading.source, boot.observed_at, 'Startup ' + show(reading.startup_input),
        'Applied revision ' + show(boot.applied_revision), 'Attempted revision ' + show(boot.attempted_revision)].filter(Boolean).join(' · '));
    }
    row.fleet.hidden = !row.d.ui_editable && !results.length && row.d.owner !== 'database';
    row.attention = !row.fleet.hidden && (!results.length || results.some(x => x !== 'Applied'));
    row.summary.textContent = results.join(', ') || 'Unknown';
  }

  window.ConfigurationFields = { add, choose, fieldFor, report, show };
})();
