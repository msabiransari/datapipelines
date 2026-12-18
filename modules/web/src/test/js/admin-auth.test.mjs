import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { createContext, runInContext } from "node:vm";

const script = readFileSync(new URL("../../main/resources/static/js/admin-auth.js", import.meta.url), "utf8");
const systemApi = "/api/system/v1/admin/auth/providers";
const businessApi = "/api/business/v1/admin/auth/provider-bindings";

function systemForm(protocol) {
  const groups = ["oidc", "oauth2"].map((name) => ({ getAttribute: () => name, hidden: false }));
  return {
    id: "system-provider-create-form",
    fields: [["protocol", protocol]],
    groups,
    getAttribute: (name) => name === "data-api-endpoint" ? systemApi : null,
    hasAttribute: () => false,
    querySelector: () => ({ value: protocol }),
    querySelectorAll: () => groups,
  };
}

function fixture(evaluations) {
  const listeners = new Map();
  const requests = [];
  let form = systemForm("oidc");
  const context = createContext({
    window: { location: { reload() {} } },
    document: {
      getElementById: (id) => id === form.id ? form : null,
      addEventListener(type, listener) {
        const handlers = listeners.get(type) || [];
        handlers.push(listener);
        listeners.set(type, handlers);
      },
    },
    FormData: class extends Map {
      constructor(element) { super(element.fields); }
    },
    fetch(url, { method }) {
      requests.push({ method, url });
      return Promise.resolve({ ok: true, json: async () => ({}) });
    },
  });
  for (let i = 0; i < evaluations; i += 1) {
    if (i > 0) form = systemForm("oauth2");
    runInContext(script, context);
  }
  return {
    form,
    requests,
    dispatch(type, target) {
      for (const listener of listeners.get(type) || []) listener({ target, preventDefault() {} });
    },
  };
}

const businessForm = {
  fields: [["label", "Binding"]],
  hasAttribute: (name) => name === "data-business-form",
  getAttribute: (name) => name === "data-business-api" ? businessApi : null,
  reset() {},
};

const button = {
  closest: () => button,
  getAttribute: (name) => ({
    "data-provider-action": "disable",
    "data-provider-id": "provider",
    "data-revision": "1",
  })[name],
};

for (const evaluations of [1, 2]) {
  test(`System create sends one POST after ${evaluations} script evaluation(s)`, () => {
    const page = fixture(evaluations);
    page.dispatch("submit", page.form);
    assert.deepEqual(page.requests, [{ method: "POST", url: systemApi }]);
  });

  test(`Business create sends one POST after ${evaluations} script evaluation(s)`, () => {
    const page = fixture(evaluations);
    page.dispatch("submit", businessForm);
    assert.deepEqual(page.requests, [{ method: "POST", url: businessApi }]);
  });

  test(`provider disable sends one PUT after ${evaluations} script evaluation(s)`, () => {
    const page = fixture(evaluations);
    page.dispatch("click", button);
    assert.deepEqual(page.requests, [{ method: "PUT", url: systemApi + "/provider" }]);
  });
}

test("a swapped form initializes its protocol fields on the second evaluation", () => {
  assert.deepEqual(fixture(1).form.groups.map((group) => group.hidden), [false, true]);
  assert.deepEqual(fixture(2).form.groups.map((group) => group.hidden), [true, false]);
});
