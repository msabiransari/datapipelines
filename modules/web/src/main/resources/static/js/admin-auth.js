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

  if (!window.__dpAdminAuthArmed) {
    window.__dpAdminAuthArmed = true;
    document.addEventListener('submit', registerProvider);
    document.addEventListener('change', updateProtocolFields);
    document.addEventListener('submit', submitBusinessForm);
    document.addEventListener('click', manageProvider);
  }

  var systemForm = document.getElementById('system-provider-create-form');
  if (systemForm) showProtocolFields(systemForm);
})();
