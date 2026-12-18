(function () {
  function readCsrfToken() {
    var meta = document.querySelector('meta[name="csrf-token"]');
    return meta ? meta.getAttribute('content') : '';
  }

  function showFeedback(text, isError) {
    var el = document.getElementById('auth-admin-feedback');
    if (!el) return;
    el.textContent = text;
    el.className = isError ? 'ds-alert ds-alert-danger u-mb-md' : 'ds-alert u-mb-md';
  }

  document.addEventListener('submit', function (event) {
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
        return resp.json().then(function (body) {
          return { ok: resp.ok, status: resp.status, body: body };
        });
      })
      .then(function (res) {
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
  });

  document.addEventListener('click', function (event) {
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
  });
})();
