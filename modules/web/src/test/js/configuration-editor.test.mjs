import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { setImmediate } from "node:timers/promises";
import { readFileSync } from "node:fs";
import test from "node:test";
import { runInNewContext } from "node:vm";

const script = readFileSync(new URL("../../main/resources/static/js/configuration-client.js", import.meta.url), "utf8");
const head = {generation: randomUUID(), revision: 7};
const tag = '"' + head.generation + ':7"';
const proposal = {tag, body: JSON.stringify({changes: [{key: 'test.window-days', action: 'set', value: 7}]})};

function harness(reply) {
  const requests = [];
  const joined = [];
  const errors = [];
  const timers = new Map();
  const document = {
    hidden: false,
    addEventListener(name, callback) { this[name] = callback; },
    removeEventListener(name) { delete this[name]; },
  };
  const window = {DpCsrf: {token: () => "csrf"}, DpSession: {leaveIfSignedOut: () => false}};
  runInNewContext(script, {
    window, document, crypto: {randomUUID},
    setTimeout(callback, delay) { timers.set(callback, delay); return callback; },
    clearTimeout(callback) { timers.delete(callback); },
    async fetch(url, init) {
      requests.push({url, init});
      const data = await reply(url.split('/').pop(), init, requests.length);
      return {ok: true, status: 200, headers: {get: name => name === "ETag" ? tag : null}, json: async () => ({data})};
    },
  });
  const client = window.ConfigurationClient.create(state => joined.push(state), error => errors.push(error));
  return {requests, client, document, joined, errors, timers};
}

test("requestIdentity", async () => {
  let drop = true;
  const {client, requests} = harness((path, options) => {
    if (options.method === "PUT" && drop) {
      drop = false;
      throw new Error("Lost receipt");
    }
    return head;
  });
  await client.preview(proposal);
  await assert.rejects(client.save(proposal), /Lost receipt/);
  assert.equal(client.canRetry(), true);
  await client.save();
  await client.save(proposal);
  const [preview, original, replay, fresh] = requests.map(request => request.init);
  assert.equal(preview.method, "POST");
  assert.equal(original.method, "PUT");
  for (const request of [preview, original, replay, fresh]) {
    assert.equal(request.headers["DP-CSRF-Token"], "csrf");
    assert.equal(request.headers["If-Match"], tag);
    assert.equal(request.body, proposal.body);
  }
  assert.equal(preview.headers["Idempotency-Key"], undefined);
  const id = original.headers["Idempotency-Key"];
  assert.match(id, /^[0-9a-f-]{36}$/);
  assert.equal(replay.headers["Idempotency-Key"], id);
  assert.notEqual(fresh.headers["Idempotency-Key"], id);
  assert.equal(client.canRetry(), false);
});

test("coherentPoll", async () => {
  let release;
  const delayed = new Promise(resolve => { release = resolve; });
  const {client, requests, joined, document, timers, errors} = harness((path, _, number) => {
    if (number === 1) return {...head, generation: randomUUID()};
    if (number === 6) return {...head, revision: 6};
    if (number === 7) assert.equal(joined.length, 0);
    if (number === 10) return delayed;
    return {...head, poll_seconds: 13, path};
  });
  await client.start();
  assert.equal(requests.length, 9);
  assert.deepEqual(joined.map(item => item.status.path), ['status']);
  assert.deepEqual([...timers.values()], [13000]);
  const old = client.refresh();
  await client.refresh();
  release({...head, revision: 6});
  await old;
  assert.equal(requests.length, 15);
  assert.equal(joined.length, 2);
  document.hidden = true;
  document.visibilitychange();
  assert.equal(timers.size, 0);
  document.hidden = false;
  document.visibilitychange();
  assert.equal(requests.length, 18);
  client.stop();
  assert.deepEqual(errors, []);
});

test("mixed responses never replace the prior snapshot, even after exhausting retries", async () => {
  const {client, errors, joined, requests} = harness((route, _, count) => {
    if (count > 3 && route === 'catalog') return {...head, generation: randomUUID()};
    return {...head, poll_seconds: 3};
  });
  await client.start();
  const first = joined[0];
  await client.refresh();
  assert.equal(requests.length, 12);
  assert.equal(joined.length, 1);
  assert.equal(first, joined[0]);
  assert.equal(errors.length, 1);
  client.stop();
});

test("an obsolete read cannot publish or schedule another poll after a write starts", async () => {
  let unblock;
  const gate = new Promise(resolve => { unblock = resolve; });
  const {client, errors, joined, timers} = harness((path, _, order) => {
    if (order === 3) return gate;
    return {...head, poll_seconds: 3};
  });
  const beforeSave = client.start();
  await client.save(proposal);
  unblock(head);
  await beforeSave;
  assert.equal(joined.length, 0);
  assert.equal(timers.size, 0);
  await client.refresh();
  assert.equal(joined.length, 1);
  assert.equal(timers.size, 1);
  client.stop();
  assert.equal(timers.size, 0);
  assert.deepEqual(errors, []);
});

const js = new URL("../../main/resources/static/js/", import.meta.url);
const commands = new URL("../../../../application/src/test/resources/configuration/commands/", import.meta.url);
const sample = name => JSON.parse(readFileSync(new URL(name + ".json", commands), "utf8"));

/** Only the parts of the DOM that the editor touches. Layout, focus order and real validation belong to the browser suite. */
class El {
  constructor(tag) {
    Object.assign(this, {tag, children: [], attributes: {}, dataset: {}, handlers: {}, value: '', isConnected: true, hidden: false});
    this.text = '';
  }
  get textContent() { return this.text + this.children.map(child => child.textContent).join(' '); }
  set textContent(value) { this.children = []; this.text = value; }
  get options() { return this.children; }
  setAttribute(name, value) { this.attributes[name] = value; }
  getAttribute(name) { return this.attributes[name]; }
  removeAttribute(name) { delete this.attributes[name]; }
  replaceChildren(...nodes) { this.text = ''; this.children = nodes; }
  append(...nodes) { this.children.push(...nodes); }
  querySelectorAll() { return this.actions ??= Array.from({length: 4}, () => new El('button')); }
  addEventListener(name, callback) { this.handlers[name] = callback; }
  checkValidity() { return this.value !== '' && Number(this.value) >= this.attributes.min && Number(this.value) <= this.attributes.max; }
  focus() { El.focused = this; }
  remove() { this.isConnected = false; }
  all() { return [this, ...this.children.flatMap(child => child.all())]; }
  find(tag) { return this.all().filter(node => node.tag === tag); }
}

/** The three production scripts over the provider's own wire examples. [answer] may replace any single reply. */
async function editor(answer = () => undefined) {
  const page = readFileSync(new URL("../../main/resources/templates/admin/configuration.html", import.meta.url), "utf8");
  const ids = Object.fromEntries([...page.matchAll(/\bid="(.*?)"/g)].map(match => [match[1], new El('div')]));
  ids.actions.content = {cloneNode: () => new El('template')};
  ids['configuration-editor'].querySelector = selector => ids[selector.slice(1)];
  ids.visibility.value = 'editable';
  const catalog = sample('catalog');
  const values = sample('values');
  const window_ = catalog.descriptors[0];
  const flag = {...window_, key: 'test.unfamiliar', label: '<b>unfamiliar</b>', type: 'boolean', constraints: {}, unit: undefined};
  catalog.descriptors.push(flag);
  values.values[flag.key] = false;
  values.origins[flag.key] = {value: true, input_kind: 'environment', alias: 'TEST_FLAG'};
  const data = {catalog, values, history: sample('history'), detail: sample('history-detail')};
  data.head = {generation: values.generation, revision: values.revision};
  const limits = {...catalog.descriptors.find(d => d.key === 'test.window-note'), key: 'test.limits'};
  catalog.descriptors.push({...limits, owner: 'deployment', default: {kind: 'literal', value: {small: 2}}});
  catalog.descriptors.push({...limits, key: 'test.credential', owner: 'database', change_via: 'rotation'});
  const reading = {status: 'applied', actual: 14, source: 'database', startup_input: {state: 'absent'}};
  data.status = {poll_seconds: 5, serving_boot_id: 'me',
    instances: [{boot_id: 'me', instance_id: 'one', settings: {[window_.key]: reading,
      'test.credential': {status: 'unknown', reason_code: 'no_sample', actual: null, source: 'unknown'}}}]};
  const requested = [];
  const document = {hidden: false, createElement: tag => new El(tag), getElementById: id => ids[id],
    get activeElement() { return El.focused; }, addEventListener() {}, removeEventListener() {}};
  const left = [];
  const DpSession = {leaveIfSignedOut(response) { if (response.status === 401) left.push(response.status); }};
  const window = {DpCsrf: {token: () => 'csrf'}, DpSession, addEventListener() {}};
  const box = {window, document, clearTimeout() {}, setTimeout() {}, crypto: {randomUUID},
    async fetch(url, options) {
      const path = url.split('/configuration/')[1];
      requested.push([options.method + ' ' + path, options]);
      const custom = await answer(options.method + ' ' + path, options, data);
      if (custom?.error) return {ok: false, status: custom.status, headers: {get: () => null}, json: async () => custom};
      const change = options.body && JSON.parse(options.body).changes[0];
      const name = path.startsWith('history/') ? 'detail' : path;
      const reply = options.method === 'PUT' ? {...sample('receipt'), revision: data.head.revision + 1} :
        options.method === 'POST' ? {...sample('preview'), ...data.head, changes: [{...change, before: {value: 14}, after: {value: change.value}}]} :
          {...data[name], ...(name === 'detail' ? {} : data.head)};
      return {ok: true, status: 200, headers: {get: () => '"' + data.head.revision + '"'}, json: async () => ({data: reply})};
    }};
  for (const kind of ['client', 'fields', 'editor']) {
    runInNewContext(readFileSync(new URL('configuration-' + kind + '.js', js), 'utf8'), box);
  }
  await setImmediate();
  const card = key => {
    const article = ids.settings.find('article').find(node => node.dataset.key === key);
    const [reset, restore, preview, save] = article.actions ?? [];
    const control = [...article.find('input'), ...article.find('select')][0];
    return {article, control, reset, restore, preview, save,
      type(text) { control.value = text; control.handlers.input(); },
      message: () => article.find('p').find(node => node.attributes.role === 'status').textContent};
  };
  const off = button => button.attributes['aria-disabled'] === 'true';
  const sent = method => requested.filter(([line]) => line.startsWith(method + ' ')).map(([, options]) => options);
  return {ids, data, card, off, sent, requested, left, days: card(window_.key), flag: card(flag.key)};
}

test("every approved control comes from its descriptor and prints it as text", async () => {
  const {ids, days, flag, card, data} = await editor();
  const controls = ids.settings.find('article').filter(node => [...node.find('input'), ...node.find('select')].length);
  assert.deepEqual(controls.map(node => node.dataset.key), data.catalog.descriptors.filter(d => d.ui_editable).map(d => d.key));
  assert.equal(flag.article.find('h3')[0].textContent, '<b>unfamiliar</b>');
  assert.equal(flag.article.find('b').length, 0);
  assert.equal(flag.control.value, 'false');
  assert.equal(days.control.value, '14');
  const note = card('test.window-note').article;
  assert.match(note.textContent, /Saved target Absent/);
  assert.match(note.textContent, /Set it and restart\./);
  assert.match(days.article.textContent, /Applied on 1 of 1 reporting servers/);
  assert.match(card('test.limits').article.textContent, /\{"small":2\}/);
  assert.match(card('test.limits').article.textContent, /Not stored here\./);
  const credential = card('test.credential').article;
  assert.match(credential.textContent, /Its value is not shown\. Changed through rotation\./);
  assert.equal(credential.find('td')[2].textContent, 'Not reported');
});

test("a save needs its own preview, and a later edit survives the receipt", async () => {
  let release;
  const {days, off, sent, ids} = await editor(line => line === 'PUT values' ? new Promise(resolve => { release = resolve; }) : undefined);
  assert.equal(off(days.save), true);
  days.type('7');
  await days.save.onclick();
  assert.equal(sent('PUT').length, 0);
  await days.preview.onclick();
  assert.equal(off(days.save), false);
  const saving = days.save.onclick();
  await setImmediate();
  assert.equal(off(days.save), true);
  days.type('9');
  release();
  await saving;
  assert.deepEqual(JSON.parse(sent('PUT')[0].body), sample('proposal'));
  assert.match(ids.notice.textContent, /Saved revision 5/);
  assert.equal(days.control.value, '9');
  assert.match(days.message(), /not saved/);
  assert.equal(off(days.save), true);
});

test("an edit during a preview discards that preview", async () => {
  let release;
  const {days, off} = await editor(line => line === 'POST preview' ? new Promise(resolve => { release = resolve; }) : undefined);
  days.type('7');
  const previewing = days.preview.onclick();
  await setImmediate();
  days.type('8');
  release();
  await previewing;
  assert.equal(days.control.value, '8');
  assert.equal(off(days.save), true);
  assert.match(days.message(), /Preview again/);
});

test("a refused bound keeps the candidate and moves focus to it without a request", async () => {
  const {days, sent} = await editor();
  days.type('0');
  await days.preview.onclick();
  assert.equal(sent('POST').length, 0);
  assert.equal(days.control.attributes['aria-invalid'], 'true');
  assert.equal(El.focused, days.control);
  assert.match(days.message(), /at least 1 days, at most 36500 days/);
});

test("reset and undo show the value they will save, and an undo survives a new revision", async () => {
  let conflict = true;
  const {ids, data, days, sent} = await editor((line, _, wire) => {
    if (line !== 'PUT values' || !conflict) return undefined;
    conflict = false;
    wire.head.revision++;
    wire.values.values['test.window-days'] = 21;
    return {status: 412, error: {code: 'configuration.stale', details: {}}, correlation_id: 'c1'};
  });
  days.type('9');
  days.reset.onclick();
  assert.equal(days.control.value, '14');
  const compare = ids.revisions.find('button').find(button => button.textContent.endsWith(' 3'));
  await compare.onclick();
  days.restore.onclick();
  assert.equal(days.control.value, '10');
  await days.preview.onclick();
  await days.save.onclick();
  await setImmediate();
  assert.match(ids.notice.textContent, /target changed.*c1/);
  assert.equal(days.control.value, '10');
  assert.match(days.article.textContent, /Saved target 21/);
  await days.preview.onclick();
  assert.deepEqual(JSON.parse(sent('POST').at(-1).body).changes, [{key: 'test.window-days', action: 'restore', from_revision: 3}]);
  data.head = {generation: randomUUID(), revision: 1};
  await ids.history.onclick();
  await setImmediate();
  await days.preview.onclick();
  assert.deepEqual(JSON.parse(sent('POST').at(-1).body).changes, [{key: 'test.window-days', action: 'set', value: 10}]);
});

test("an uncertain save offers only its own repeat", async () => {
  let lost = true;
  const {ids, days, off, sent} = await editor(line => {
    if (line !== 'PUT values' || !lost) return undefined;
    lost = false;
    throw new Error('Lost receipt');
  });
  days.type('7');
  await days.preview.onclick();
  await days.save.onclick();
  assert.equal(ids.retry.hidden, false);
  assert.equal(off(days.preview), true);
  await days.preview.onclick();
  assert.equal(sent('POST').length, 1);
  ids.retry.focus();
  await ids.retry.onclick();
  const [first, second] = sent('PUT');
  assert.equal(second.headers['Idempotency-Key'], first.headers['Idempotency-Key']);
  assert.equal(second.body, first.body);
  assert.equal(ids.retry.hidden, true);
  assert.equal(El.focused, days.control);
});

test("a lost session removes every value", async () => {
  const {ids, days, left} = await editor(line => line === 'POST preview' ? {status: 401, error: {code: 'auth.required'}} : undefined);
  ids['configuration-editor'].querySelector = selector =>
    ids['configuration-editor'].children.length ? null : ids[selector.slice(1)];
  days.type('7');
  await days.preview.onclick();
  assert.equal(ids['configuration-editor'].textContent, 'Access expired. Sign in again.');
  assert.deepEqual(left, [401]);
});

test("an unavailable answer to a save is confirmed with the same request", async () => {
  let refused = false;
  const {ids, days, sent} = await editor(line => {
    if (line !== 'PUT values' || refused) return undefined;
    refused = true;
    return {status: 503, error: {code: 'configuration.unavailable'}};
  });
  days.type('7');
  await days.preview.onclick();
  await days.save.onclick();
  assert.equal(ids.retry.hidden, false);
  await ids.retry.onclick();
  const [first, again] = sent('PUT');
  assert.equal(sent('PUT').length, 2);
  assert.equal(again.headers['Idempotency-Key'], first.headers['Idempotency-Key']);
  assert.equal(again.headers['If-Match'], first.headers['If-Match']);
  assert.equal(again.body, first.body);
  assert.equal(ids.retry.hidden, true);
});
