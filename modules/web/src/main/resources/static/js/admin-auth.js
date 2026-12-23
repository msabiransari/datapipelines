(function () {
  /** The double-submit token from the shared reader (csrf.js, loaded before this script); the layout renders no meta tag. */
  function readCsrfToken() {
    return window.DpCsrf ? window.DpCsrf.token() : '';
  }

  var OAUTH2_FIELDS = ['authorization_uri', 'token_uri', 'user_info_uri', 'user_name_attribute', 'emails_uri'];
  var LIST_FIELDS = ['redirects', 'audiences'];
  var KEY_FIELDS = ['kid', 'key_source', 'public_key_jwk_json', 'managed_jwks_uri', 'owner_principal_id', 'valid_from', 'valid_until'];

  function showFeedback(text, isError) {
    var el = document.getElementById('auth-admin-feedback');
    if (!el) return;
    el.textContent = text;
    el.className = isError ? 'ds-alert ds-alert-danger u-mb-md' : 'ds-alert u-mb-md';
  }

  function registerProvider(event) {
    var form = event.target;
    if (!form || form.id !== 'system-provider-create-form') return;
    event.preventDefault();
    var fd = new FormData(form);
    var payload = {
      registration_id: (fd.get('registration_id') || '').toString().trim(),
      display_name: (fd.get('display_name') || '').toString().trim(),
      protocol: (fd.get('protocol') || 'oidc').toString().trim(),
      client_id: (fd.get('client_id') || '').toString().trim(),
    };
    var issuer = (fd.get('issuer_uri') || '').toString().trim();
    if (issuer) payload.issuer_uri = issuer;
    var secret = (fd.get('client_secret') || '').toString();
    if (secret) payload.client_secret = secret;
    if (payload.protocol === 'oauth2') {
      OAUTH2_FIELDS.forEach(function (name) {
        var value = (fd.get(name) || '').toString().trim();
        if (value) payload[name] = value;
      });
      payload.scopes = (fd.get('scopes') || '').toString().split(/\s+/).filter(Boolean);
    }

    fetch(form.getAttribute('data-api-endpoint'), {
      method: 'POST',
      credentials: 'same-origin',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json',
        'DP-CSRF-Token': readCsrfToken(),
      },
      body: JSON.stringify(payload),
    })
      .then(function (resp) {
        if (window.DpSession.leaveIfSignedOut(resp)) return null;
        return resp.json().then(function (body) {
          return { ok: resp.ok, status: resp.status, body: body };
        });
      })
      .then(function (res) {
        if (!res) return;
        if (res.ok) {
          window.location.reload();
        } else {
          var msg = (res.body && res.body.error && res.body.error.message) || 'Provider registration failed';
          showFeedback(msg, true);
        }
      })
      .catch(function () {
        showFeedback('Network error while contacting provider registry API', true);
      });
  }

  function showProtocolFields(form) {
    var select = form.querySelector('select[name="protocol"]');
    if (!select) return;
    form.querySelectorAll('[data-protocol-fields]').forEach(function (group) {
      group.hidden = group.getAttribute('data-protocol-fields') !== select.value;
    });
  }

  function updateProtocolFields(event) {
    var form = event.target.closest && event.target.closest('#system-provider-create-form');
    if (form) showProtocolFields(form);
  }

  /** One Business create form as its POST body: lists split by line, the key fields nested as initial_key, blanks left out. */
  function businessPayload(form) {
    var payload = {};
    var key = {};
    new FormData(form).forEach(function (raw, name) {
      var value = raw.toString().trim();
      if (!value) return;
      if (LIST_FIELDS.indexOf(name) >= 0) {
        payload[name] = value.split(/\r?\n/).map(function (line) { return line.trim(); }).filter(Boolean);
      } else if (KEY_FIELDS.indexOf(name) >= 0) {
        key[name] = value;
      } else {
        payload[name] = value;
      }
    });
    if (Object.keys(key).length) payload.initial_key = key;
    return payload;
  }

  function submitBusinessForm(event) {
    var form = event.target;
    if (!form || !form.hasAttribute('data-business-form')) return;
    event.preventDefault();
    var root = document.getElementById('business-auth-root');
    fetch(form.getAttribute('data-business-api'), {
      method: 'POST',
      credentials: 'same-origin',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json',
        'DP-CSRF-Token': readCsrfToken(),
        'X-Page-Context': root ? root.getAttribute('data-page-context') || '' : '',
      },
      body: JSON.stringify(businessPayload(form)),
    })
      .then(function (resp) {
        if (window.DpSession.leaveIfSignedOut(resp)) return null;
        return resp.json().then(
          function (body) { return { ok: resp.ok, body: body }; },
          function () { return { ok: resp.ok, body: null }; }
        );
      })
      .then(function (res) {
        if (!res) return;
        if (res.ok) {
          form.reset();
          showFeedback('Saved.', false);
        } else {
          showFeedback((res.body && res.body.error && res.body.error.message) || 'The request was refused', true);
        }
      })
      .catch(function () {
        showFeedback('Network error while contacting the Business registry API', true);
      });
  }

  function manageProvider(event) {
    var btn = event.target.closest('[data-provider-action]');
    if (!btn) return;
    var action = btn.getAttribute('data-provider-action');
    var id = btn.getAttribute('data-provider-id');
    var rev = parseInt(btn.getAttribute('data-revision') || '0', 10);
    if (!id || !rev) return;

    var method = action === 'revoke' ? 'DELETE' : 'PUT';
    var payload =
      action === 'revoke'
        ? { expected_revision: rev, reason: 'Revoked by administrator' }
        : { expected_revision: rev, state: action === 'disable' ? 'DISABLED' : 'ACTIVE' };

    fetch('/api/system/v1/admin/auth/providers/' + encodeURIComponent(id), {
      method: method,
      credentials: 'same-origin',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json',
        'DP-CSRF-Token': readCsrfToken(),
      },
      body: JSON.stringify(payload),
    })
      .then(function (resp) {
        if (window.DpSession.leaveIfSignedOut(resp)) return;
        if (resp.ok || resp.status === 202) {
          window.location.reload();
        } else {
          return resp.json().then(function (body) {
            var msg = (body && body.error && body.error.message) || 'Provider update failed';
            showFeedback(msg, true);
          });
        }
      })
      .catch(function () {
        showFeedback('Network error while updating provider', true);
      });
  }

  /** The entry variant of the two item routes (#1338): its media type, and each action's exact fields and their types. */
  var ENTRY_MEDIA = 'application/vnd.datapipelines.entry.v1+json';
  var ENTRY_COMMANDS = {
    'entry-approve': {
      action: 'approve',
      fields: { expected_provider_revision: 'int', side: 'text', kind: 'text', origin: 'optional', redirect: 'text' },
    },
    'entry-withdraw': {
      action: 'withdraw',
      fields: { expected_provider_revision: 'int', approval_id: 'text', expected_approval_revision: 'int', reason: 'text' },
    },
    'client-entry-bind': {
      action: 'bind',
      fields: {
        expected_client_revision: 'int',
        approval_id: 'text',
        expected_approval_revision: 'int',
        provider_binding_id: 'text',
        audience: 'text',
        fixed_tenant_id: 'optional',
        sibling_entry_id: 'optional',
        expected_sibling_revision: 'optionalInt',
      },
    },
    'client-entry-end': {
      action: 'end',
      fields: { expected_client_revision: 'int', entry_id: 'text', expected_entry_revision: 'int', reason: 'text' },
    },
  };

  /** A fresh UUID for the Idempotency-Key header; every entry command carries its own. */
  function newIdempotencyKey() {
    if (window.crypto && typeof window.crypto.randomUUID === 'function') return window.crypto.randomUUID();
    var b = window.crypto.getRandomValues(new Uint8Array(16));
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    var hex = Array.prototype.map.call(b, function (x) { return (x + 0x100).toString(16).slice(1); }).join('');
    return hex.slice(0, 8) + '-' + hex.slice(8, 12) + '-' + hex.slice(12, 16) + '-' + hex.slice(16, 20) + '-' + hex.slice(20);
  }

  /** Exactly the action's fields: blanks become null where the field is optional, revisions become integers. */
  function entryPayload(form, command) {
    var fd = new FormData(form);
    var payload = { action: command.action };
    Object.keys(command.fields).forEach(function (name) {
      var raw = (fd.get(name) || '').toString().trim();
      var type = command.fields[name];
      if (type === 'int' || type === 'optionalInt') {
        payload[name] = raw ? parseInt(raw, 10) : null;
      } else if (type === 'optional') {
        payload[name] = raw || null;
      } else {
        payload[name] = raw;
      }
    });
    return payload;
  }

  function entryHeaders(withBody) {
    var headers = { Accept: ENTRY_MEDIA, 'DP-CSRF-Token': readCsrfToken() };
    var root = document.getElementById('business-auth-root');
    if (root) headers['X-Page-Context'] = root.getAttribute('data-page-context') || '';
    if (withBody) {
      headers['Content-Type'] = ENTRY_MEDIA;
      headers['Idempotency-Key'] = newIdempotencyKey();
    }
    return headers;
  }

  /** A next cursor belongs to the item it came from: the field keeps both, so that another item starts at its first page. */
  function storeNextCursor(form, target, next) {
    var field = form.querySelector('input[name="cursor"]');
    if (!field) return;
    field.value = next || '';
    field.setAttribute('data-next-cursor', field.value);
    field.setAttribute('data-next-cursor-target', target);
  }

  /** The cursor to send for [target]: a stored one only for its own item, and one that somebody typed as it stands. */
  function cursorFor(form, target) {
    var field = form.querySelector('input[name="cursor"]');
    if (!field) return '';
    var cursor = field.value.trim();
    var stored = cursor === field.getAttribute('data-next-cursor');
    if (stored && field.getAttribute('data-next-cursor-target') !== target) {
      field.value = '';
      return '';
    }
    return cursor;
  }

  /** One page of rows as text cells, in the table's declared column order; nothing is parsed as markup. */
  function renderEntryRows(form, verb, page) {
    var section = form.closest('section') || document;
    var body = section.querySelector('[data-entry-rows="' + verb + '"]');
    if (!body) return;
    var columns = (body.getAttribute('data-entry-columns') || '').split(/\s+/).filter(Boolean);
    body.textContent = '';
    (page.items || []).forEach(function (item) {
      var tr = document.createElement('tr');
      columns.forEach(function (column) {
        var td = document.createElement('td');
        var value = item[column];
        td.textContent = value === null || value === undefined ? '' : String(value);
        tr.appendChild(td);
      });
      body.appendChild(tr);
    });
  }

  function submitEntryForm(event) {
    var form = event.target;
    if (!form || !form.hasAttribute('data-entry-form')) return;
    event.preventDefault();
    var verb = form.getAttribute('data-entry-form');
    var fd = new FormData(form);
    var target = (fd.get('target_id') || '').toString().trim();
    if (!target) return;
    var url = form.getAttribute('data-entry-route') + encodeURIComponent(target);
    var command = ENTRY_COMMANDS[verb];
    var init = { credentials: 'same-origin', headers: entryHeaders(!!command) };
    if (command) {
      init.method = 'PUT';
      init.body = JSON.stringify(entryPayload(form, command));
    } else {
      init.method = 'GET';
      var cursor = cursorFor(form, target);
      if (cursor) url += '?cursor=' + encodeURIComponent(cursor);
    }
    fetch(url, init)
      .then(function (resp) {
        if (window.DpSession.leaveIfSignedOut(resp)) return null;
        return resp.json().then(
          function (body) { return { ok: resp.ok, status: resp.status, body: body }; },
          function () { return { ok: resp.ok, status: resp.status, body: null }; }
        );
      })
      .then(function (res) {
        if (!res) return;
        if (!res.ok) {
          showFeedback((res.body && res.body.error && res.body.error.message) || 'The request was refused', true);
        } else if (command) {
          showFeedback(res.status === 202 ? 'Accepted; the change completes once admitted work settles.' : 'Saved.', false);
        } else {
          var page = (res.body && res.body.data) || {};
          renderEntryRows(form, verb, page);
          storeNextCursor(form, target, page.next_cursor);
        }
      })
      .catch(function () {
        showFeedback('Network error while contacting the registry API', true);
      });
  }

  if (!window.__dpAdminAuthArmed) {
    window.__dpAdminAuthArmed = true;
    document.addEventListener('submit', registerProvider);
    document.addEventListener('change', updateProtocolFields);
    document.addEventListener('submit', submitBusinessForm);
    document.addEventListener('submit', submitEntryForm);
    document.addEventListener('click', manageProvider);
  }

  var systemForm = document.getElementById('system-provider-create-form');
  if (systemForm) showProtocolFields(systemForm);
})();
