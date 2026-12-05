/*
 * 188 (#188) — the API keys screen: the create modal's open/close, the kind→bindings and
 * expiry→date syncs, the arm-on-arrival init, and the one-time secret's Copy button
 * (partials/api-key-created.html, swapped in by htmx after a mint). Until 188 this was
 * an inline <script> at the foot of templates/api/keys.html and five controls were
 * `onclick`/`onchange` attributes; the enforced CSP (SecurityHeaders: `script-src
 * 'self'`, no 'unsafe-inline') moved the body here UNCHANGED and the attributes became
 * `data-action` values read by the delegated listeners at the end of this file.
 *
 * Loaded from the page's content fragment, so under hx-boost it is re-evaluated on
 * every arrival — exactly as the inline script was (076 §D). The document-level
 * listeners are armed ONCE (window flag, shell.js's own pattern); the per-arrival
 * init re-runs because the form and the created-panel are new elements each time.
 */
(function () {
  "use strict";
  // 287 (#287): show/hide through the `u-backdrop-hidden` class, never an inline `display` —
  // a class leaves no `style` attribute for htmx's history snapshot to serialise into an
  // inline style the CSP refuses on Back.
  function showKeyModal() {
    document.getElementById('key-modal').classList.remove('u-backdrop-hidden');
  }
  function hideKeyModal() {
    document.getElementById('key-modal').classList.add('u-backdrop-hidden');
  }
  // The kind decides whether associations exist at all (auth §7.7): bindings on a server
  // key are REFUSED by the server, not dropped, so the form must not carry any. Disabled
  // inputs are not submitted, which is the point — hiding alone would still POST a stale
  // value.
  function keyKindChanged() {
    var checked = document.querySelector('#createKeyForm input[name=kind]:checked');
    var wantsBindings = checked && checked.getAttribute('data-bindings') === 'true';
    var bindingsField = document.getElementById('key-bindings-field');
    bindingsField.classList.toggle('u-hidden', !wantsBindings);
    var boxes = bindingsField.querySelectorAll('input[name=bindings]');
    for (var i = 0; i < boxes.length; i++) { boxes[i].disabled = !wantsBindings; }
    // Keys v2 (A13/A14): the mcp kind carries a ROLE chosen from the card's options — the
    // subset rule filtered them server-side before this form ever rendered. Disabled inputs
    // are not submitted, which keeps a stale role off the POST when another kind is chosen.
    var roleField = document.getElementById('key-role-field');
    var roleSelect = document.getElementById('key-role');
    var roles = checked ? (checked.getAttribute('data-roles') || '') : '';
    roleField.classList.toggle('u-hidden', roles === '');
    roleSelect.disabled = roles === '';
    roleSelect.innerHTML = '';
    if (roles !== '') {
      roles.split('|').forEach(function (pair) {
        var wire = pair.split(':')[0];
        var label = pair.split(':')[1];
        var option = document.createElement('option');
        option.value = wire;
        option.textContent = label;
        roleSelect.appendChild(option);
      });
    }
  }
  function keyExpiryChanged() {
    var custom = document.getElementById('key-expiry').value === 'custom';
    var date = document.getElementById('key-expiry-date');
    date.classList.toggle('u-hidden', !custom);
    date.disabled = !custom;
  }
  // 076 §D: arm immediately when this fragment arrives in a boosted swap
  // (DOMContentLoaded has long fired); wait for the parse only on a cold load.
  var initKeyForm = function() {
    if (!document.getElementById('createKeyForm')) return;
    keyKindChanged();
    keyExpiryChanged();
    var created = document.getElementById('keyCreated');
    if (!created) return;
    var observer = new MutationObserver(function() {
      // Condition on CONTENT ARRIVING, never on the panel still being hidden: the second
      // mint of a session finds the panel already visible. The OOB swap already refreshed
      // the table and pointed a toast at this panel — no refetch; just select the secret.
      if (created.children.length > 0) {
        created.classList.remove('u-hidden');
        hideKeyModal();
        document.getElementById('createKeyForm').reset();
        keyKindChanged();
        keyExpiryChanged();
        setTimeout(function() {
          var secret = created.querySelector('input');
          if (secret) secret.select();
        }, 50);
      }
    });
    observer.observe(created, {childList: true, subtree: true});
  };
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initKeyForm);
  } else {
    initKeyForm();
  }

  // #1137: redraw the key table's rows from the server (the page's own GET, only its
  // #keys-table-body rows swapped in) and re-open the editor whose form posts to [postUrl].
  function redrawKeyRows(postUrl) {
    if (!window.htmx || !document.getElementById("keys-table-body")) return;
    window.htmx.ajax("GET", "/api-keys", {
      target: "#keys-table-body",
      swap: "innerHTML ignoreTitle:true",
      select: "#keys-table-body > tr",
    }).then(function () {
      if (!postUrl) return;
      var forms = document.querySelectorAll("#keys-table-body .app-assoc-form");
      for (var i = 0; i < forms.length; i++) {
        if (forms[i].getAttribute("hx-post") === postUrl) {
          var details = forms[i].closest("details");
          if (details) details.open = true;
        }
      }
    }, function () { /* the reset above is the floor when the re-read fails */ });
  }

  if (!window.__dpApiKeysArmed) {
    window.__dpApiKeysArmed = true;
    document.body.addEventListener("click", function (evt) {
      var el = evt.target.closest && evt.target.closest("[data-action]");
      if (!el) return;
      var action = el.getAttribute("data-action");
      if (action === "key-modal-open") { evt.preventDefault(); showKeyModal(); }
      else if (action === "key-modal-close") { evt.preventDefault(); hideKeyModal(); }
      else if (action === "copy-previous-value") {
        // The one-time secret panel: the field before the button holds the plaintext.
        evt.preventDefault();
        var field = el.previousElementSibling;
        if (field && navigator.clipboard) navigator.clipboard.writeText(field.value);
      }
    });
    document.body.addEventListener("change", function (evt) {
      var t = evt.target;
      if (!t) return;
      if (t.name === "kind" && t.closest && t.closest("#createKeyForm")) keyKindChanged();
      else if (t.id === "key-expiry") keyExpiryChanged();
      else if (t.name === "namespaceWrites" && t.checked && t.closest) {
        // #1137: namespace writes ride the node's GET association — ticking the box ticks the node
        // too, so the save binds and marks it together (the server refuses a marker on a node that
        // is neither bound nor ticked).
        var node = t.closest(".app-assoc-node");
        var get = node && node.querySelector("input[name=bindings]");
        if (get) get.checked = true;
      }
    });
    // #1137: a refused save is a toast (UiExceptionHandler), and htmx swaps nothing into the
    // table — so the form would keep showing the unsaved ticks as if they were stored, and the
    // HTML it was drawn with may be older than what is stored now (a change made elsewhere).
    // So the key table's rows are read again from the server and drawn again: a same-origin GET
    // of the page this caller already holds (it renders #keys-table-body), no form data, no write.
    // Every box and every drawn field is then the state stored at that moment, and the editor
    // that was open is opened again. Both association forms (endpoint and dashboard folders)
    // share .app-assoc-form and take this path. The form is reset FIRST: if the re-read itself
    // fails, the form still shows its drawn state, never an unsaved tick as stored.
    document.body.addEventListener("htmx:responseError", function (evt) {
      var elt = evt.detail && evt.detail.elt;
      var form = elt && elt.closest && elt.closest(".app-assoc-form");
      if (!form) return;
      form.reset();
      redrawKeyRows(form.getAttribute("hx-post"));
    });
  }
})();
