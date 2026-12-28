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

const ENDED = 'Access expired. Sign in again.';
const ROLE = {status: 403, error: {code: 'auth.role_required'}};
const HOMELESS = {status: 404, error: {code: 'workspace.not_found'}};
const EXPIRED = {status: 401, error: {code: 'auth.session.expired'}};
const DOWN = {status: 503, error: {code: 'configuration.unavailable'}};
const MISSING = {status: 404, error: {code: 'configuration.revision_missing'}};
const turns = async (count = 4) => { for (let turn = 0; turn < count; turn++) await setImmediate(); };

function harness(reply) {
  const requests = [];
  const joined = [];
  const errors = [];
  const denials = [];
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
      if (data.error) return {ok: false, status: data.status, headers: {get: () => null}, json: async () => data};
      return {ok: true, status: 200, headers: {get: name => name === "ETag" ? tag : null}, json: async () => ({data})};
    },
  });
  const client = window.ConfigurationClient.create(
    state => joined.push(state), error => errors.push(error), () => denials.push(requests.length), () => true);
  return {requests, client, document, joined, errors, denials, timers};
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

test("the client is silent after a denial", async () => {
  let refused = false;
  const {client, requests, joined, errors, denials, timers} = harness(path =>
    refused && path === 'values' ? ROLE : {...head, poll_seconds: 3});
  await client.start();
  assert.equal(joined.length, 1);
  assert.equal(timers.size, 1);
  refused = true;
  await client.refresh();
  assert.equal(denials.length, 1);
  assert.equal(timers.size, 0);
  const sent = requests.length;
  refused = false;
  await client.refresh();
  await assert.rejects(client.save(proposal), /has ended/);
  await assert.rejects(client.preview(proposal), /has ended/);
  await assert.rejects(client.history(), /has ended/);
  await assert.rejects(client.detail(3), /has ended/);
  assert.equal(client.canRetry(), false);
  assert.equal(requests.length, sent);
  assert.equal(joined.length, 1);
  assert.equal(denials.length, 1);
  assert.deepEqual(errors, []);
  assert.equal(timers.size, 0);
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
  set textContent(value) { this.replaceChildren(); this.text = value; }
  scrollIntoView() { this.scrolled = true; }
  after(node) {
    if (!this.parent) return;
    node.remove();
    this.parent.insert(node, this.parent.children.indexOf(this) + 1);
  }
  get options() { return this.children; }
  setAttribute(name, value) { this.attributes[name] = value; }
  getAttribute(name) { return this.attributes[name]; }
  removeAttribute(name) { delete this.attributes[name]; }
  replaceChildren(...nodes) {
    for (const child of [...this.children]) child.remove();
    this.text = '';
    this.append(...nodes);
  }
  insert(node, index) {
    node.parent = this;
    for (const child of node.all()) child.isConnected = this.isConnected;
    this.children.splice(index, 0, node);
  }
  append(...nodes) {
    for (const value of nodes) {
      const node = value instanceof El ? value : Object.assign(new El('#text'), {text: String(value)});
      node.remove();
      this.insert(node, this.children.length);
    }
  }
  querySelectorAll() { return this.actions ??= Array.from({length: 4}, () => new El('button')); }
  addEventListener(name, callback) { this.handlers[name] = callback; }
  checkValidity() { return this.value !== '' && Number(this.value) >= this.attributes.min && Number(this.value) <= this.attributes.max; }
  focus() { El.focused = this; }
  remove() {
    if (this.parent) this.parent.children.splice(this.parent.children.indexOf(this), 1);
    this.parent = null;
    for (const node of this.all()) node.isConnected = false;
  }
  all() { return [this, ...this.children.flatMap(child => child.all())]; }
  find(tag) { return this.all().filter(node => node.tag === tag); }
}

/** The three production scripts over the provider's own wire examples. [answer] may replace any single reply. */
async function editor(answer = () => undefined) {
  const page = readFileSync(new URL("../../main/resources/templates/admin/configuration.html", import.meta.url), "utf8");
  const ids = Object.fromEntries([...page.matchAll(/\bid="(.*?)"/g)].map(match => [match[1], new El('div')]));
  ids.actions.content = {cloneNode: () => new El('template')};
  const root = ids['configuration-editor'];
  ids.timeline.append(ids.revisions, ids.more, ids.comparison);
  root.querySelector = selector => {
    const hit = ids[selector.slice(1)];
    return root.children.length || !hit?.isConnected ? null : hit;
  };
  ids.visibility.value = 'all';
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
  let client;
  const requested = [];
  // What is registered now, beside every callback the page ever handed out, which a test may still call.
  const listeners = new Map();
  const held = new Map();
  const timers = new Map();
  const recorded = [];
  const document = {hidden: false, createElement: tag => new El(tag), getElementById: id => ids[id],
    get activeElement() { return El.focused; },
    addEventListener(name, callback) { listeners.set(name, callback); held.set(name, callback); },
    removeEventListener(name, callback) { if (listeners.get(name) === callback) listeners.delete(name); }};
  const left = [];
  const DpSession = {leaveIfSignedOut(response) { if (response.status === 401) left.push(response.status); }};
  const pageEvents = new Map();
  const window = {DpCsrf: {token: () => 'csrf'}, DpSession,
    addEventListener(name, callback) { pageEvents.set(name, callback); },
    removeEventListener(name, callback) { if (pageEvents.get(name) === callback) pageEvents.delete(name); }};
  const box = {window, document, crypto: {randomUUID},
    setTimeout(callback) { const id = {}; timers.set(id, callback); recorded.push(callback); return id; },
    clearTimeout(id) { timers.delete(id); },
    async fetch(url, options) {
      const path = url.split('/configuration/')[1];
      requested.push([options.method + ' ' + path, options]);
      const custom = await answer(options.method + ' ' + path, options, data);
      if (custom?.error) return {ok: false, status: custom.status, headers: {get: () => null}, json: async () => custom};
      if (custom?.data) return {ok: true, status: 200, headers: {get: () => '"' + data.head.revision + '"'}, json: async () => ({data: custom.data})};
      const change = options.body && JSON.parse(options.body).changes[0];
      const name = path.startsWith('history/') ? 'detail' : path;
      const reply = options.method === 'PUT' ? {...sample('receipt'), revision: data.head.revision + 1} :
        options.method === 'POST' ? {...sample('preview'), ...data.head, changes: [{...change, before: {value: 14}, after: {value: change.value}}]} :
          {...data[name], ...(name === 'detail' || name.includes('?cursor=') ? {} : data.head)};
      return {ok: true, status: 200, headers: {get: () => '"' + data.head.revision + '"'}, json: async () => ({data: reply})};
    }};
  for (const kind of ['client', 'fields', 'editor']) {
    runInNewContext(readFileSync(new URL('configuration-' + kind + '.js', js), 'utf8'), box);
    if (kind !== 'client') continue;
    const create = window.ConfigurationClient.create;
    window.ConfigurationClient.create = (...args) => client = create(...args);
  }
  await setImmediate();
  const card = key => {
    const link = ids.entries.find('tr').find(node => node.dataset.key === key).find('a')[0];
    link.onclick({preventDefault() {}});
    const article = ids.detail.find('article')[0];
    assert.equal(article.dataset.key, key);
    const [reset, restore, preview, save] = article.actions ?? [];
    const control = [...article.find('input'), ...article.find('select')][0];
    return {article, control, reset, restore, preview, save,
      type(text) { control.value = text; control.handlers.input(); },
      message: () => article.find('p').find(node => node.attributes.role === 'status').textContent};
  };
  const off = button => button.attributes['aria-disabled'] === 'true';
  const sent = method => requested.filter(([line]) => line.startsWith(method + ' ')).map(([, options]) => options);
  const poll = () => held.get('visibilitychange')();
  /** Everything that could still act after the end: the callback of the document and each timer that was ever armed. */
  const stir = async () => {
    poll();
    for (const callback of [...recorded]) callback();
    await turns();
  };
  const days = card(window_.key);
  const switchCard = card(flag.key);
  card(window_.key);
  return {ids, data, card, fields: window.ConfigurationFields, off, sent, requested, left, root, document, listeners, pageEvents, timers, client, poll, stir,
    days, flag: switchCard};
}

test("a denial that loses the race still ends the editor", async () => {
  let late;
  const {root, days, poll} = await editor(async line => {
    if (!late) return undefined;
    if (line === 'GET catalog') return DOWN;
    await setImmediate();
    return ROLE;
  });
  days.type('7');
  late = true;
  poll();
  await turns();
  assert.equal(root.textContent, ENDED);
});

test("a refusal for want of a workspace ends the editor", async () => {
  let homeless = false;
  const {root, days, requested, timers, poll, stir} = await editor(() => homeless ? HOMELESS : undefined);
  days.type('7');
  homeless = true;
  poll();
  await turns();
  assert.equal(root.textContent, ENDED);
  const before = requested.length;
  await stir();
  assert.equal(requested.length, before);
  assert.equal(timers.size, 0);
});

/** One answer that waits until the test releases it. */
function hold() {
  let release;
  const reply = new Promise(resolve => { release = resolve; });
  return {reply, release};
}

/** An editor with a typed draft, whose replies the test may change at any time. */
async function steered() {
  let answer = () => undefined;
  const page = await editor((...call) => answer(...call));
  page.days.type('7');
  return {...page, reply(next) { answer = next; }, lines: () => page.requested.map(([line]) => line)};
}

/** A steered editor whose save reached the server but whose receipt did not come back. */
async function uncertain() {
  const page = await steered();
  await page.days.preview.onclick();
  page.reply(line => { if (line === 'PUT values') throw new Error('Lost receipt'); });
  await page.days.save.onclick();
  assert.equal(page.ids.retry.hidden, false);
  assert.equal(page.client.canRetry(), true);
  page.reply(() => undefined);
  return page;
}

const revision = (page, number) =>
  page.ids.revisions.find('button').find(button => button.textContent === 'Compare revision ' + number);

/** The end as a reader sees it and as the client keeps it. */
function over({root, client, timers, listeners}) {
  assert.equal(root.textContent, ENDED);
  assert.equal(root.children.length, 1);
  assert.equal(client.canRetry(), false);
  assert.equal(timers.size, 0);
  assert.equal(listeners.size, 0);
}

function alive({root, days, client}, draft = '7') {
  assert.equal(root.children.length, 0);
  assert.equal(days.control.value, draft);
  assert.equal(client.ended(), false);
}

test("deniedOnEveryRead", async () => {
  const poll = page => page.poll();
  const older = async page => {
    page.data.history.next_cursor = 'c1';
    await page.ids.history.onclick();
    return page.ids.more.onclick();
  };
  const reads = {
    'GET catalog': poll, 'GET values': poll, 'GET status': poll,
    'GET history': page => page.ids.history.onclick(),
    'GET history?cursor=c1': older,
    'GET history/3': page => revision(page, 3).onclick(),
  };
  for (const denial of [ROLE, HOMELESS]) {
    for (const [read, act] of Object.entries(reads)) {
      const page = await steered();
      page.reply(line => line === read ? denial : undefined);
      await act(page);
      await turns();
      assert.equal(page.lines().at(-1).startsWith('GET '), true, read);
      assert.equal(page.lines().includes(read), true, read);
      over(page);
    }
  }
});

test("deniedOnEveryWrite", async () => {
  const writes = {
    async preview() {
      const page = await steered();
      return [page, 'POST preview', () => page.days.preview.onclick()];
    },
    async save() {
      const page = await steered();
      await page.days.preview.onclick();
      return [page, 'PUT values', () => page.days.save.onclick()];
    },
    async repeat() {
      const page = await uncertain();
      return [page, 'PUT values', () => page.ids.retry.onclick()];
    },
  };
  for (const denial of [ROLE, HOMELESS]) {
    for (const [name, prepare] of Object.entries(writes)) {
      const [page, write, act] = await prepare();
      page.reply(line => line === write ? denial : undefined);
      await act();
      await turns();
      assert.equal(page.lines().at(-1), write, name);
      over(page);
      assert.doesNotMatch(page.ids.notice.textContent, /Saved revision/);
    }
  }
});

test("deniedBehindAnotherFailure", async () => {
  const reads = ['GET catalog', 'GET values', 'GET status'];
  const runs = reads.flatMap(late => [[steered, late, ROLE], [uncertain, late, ROLE]]);
  for (const [prepare, late, denial] of [...runs, [steered, 'GET status', HOMELESS]]) {
    const page = await prepare();
    const slow = hold();
    const first = reads.find(read => read !== late);
    page.reply(line => line === first ? DOWN : line === late ? slow.reply : undefined);
    page.poll();
    await turns();
    assert.match(page.ids.notice.textContent, /cannot reach the configuration store/);
    alive(page);
    assert.equal(page.ids.retry.hidden, prepare === steered);
    slow.release(denial);
    await turns();
    over(page);
  }
});

test("deniedAfterBeingReplaced", async () => {
  const replaced = {
    async 'a poll by a newer poll'(page, slow) {
      page.reply(line => line === 'GET values' ? slow.reply : undefined);
      page.poll();
      await turns();
      page.reply(() => undefined);
      page.poll();
    },
    async 'a poll by a save'(page, slow) {
      await page.days.preview.onclick();
      page.reply(line => line === 'GET status' || line === 'PUT values' ? slow.reply : undefined);
      page.poll();
      await turns();
      page.days.save.onclick();
      await turns();
      assert.equal(page.lines().at(-1), 'PUT values');
    },
    async 'a poll by a hidden tab'(page, slow) {
      page.reply(line => line === 'GET catalog' ? slow.reply : undefined);
      page.poll();
      await turns();
      page.document.hidden = true;
      page.poll();
    },
    async 'a history read by a newer one'(page, slow) {
      page.reply(line => line === 'GET history' ? slow.reply : undefined);
      page.ids.history.onclick();
      await turns();
      page.reply(() => undefined);
      await page.ids.history.onclick();
      assert.notEqual(revision(page, 3), undefined);
    },
    async 'a history read by a comparison'(page, slow) {
      const compare = revision(page, 3);
      page.reply(line => line === 'GET history' ? slow.reply : undefined);
      page.ids.history.onclick();
      await turns();
      await compare.onclick();
    },
    async 'a history read by a changed head'(page, slow) {
      page.reply(line => line === 'GET history' ? slow.reply : undefined);
      page.ids.history.onclick();
      await turns();
      page.reply(() => undefined);
      page.data.head = {...page.data.head, revision: page.data.head.revision + 1};
      page.poll();
      await turns();
      assert.match(page.ids.fleet.textContent, /Saved revision 5\./);
    },
    async 'a history detail by another comparison'(page, slow) {
      page.reply(line => line === 'GET history/3' ? slow.reply : undefined);
      revision(page, 3).onclick();
      await turns();
      await revision(page, 2).onclick();
    },
  };
  for (const [name, replace] of Object.entries(replaced)) {
    const page = await steered();
    const slow = hold();
    await replace(page, slow);
    await turns();
    alive(page);
    slow.release(ROLE);
    await turns();
    assert.equal(page.root.textContent, ENDED, name);
    over(page);
  }
});

test("deniedThenAnswered", async () => {
  /** The denial arrives while [line] is out. Then [line] gets its good answer. */
  async function late(page, held, denied) {
    const slow = hold();
    page.reply(line => held.includes(line) ? slow.reply : line === denied ? ROLE : undefined);
    return slow;
  }
  async function finish(page, slow, name) {
    over(page);
    const notice = page.ids.notice.textContent;
    const sent = page.requested.length;
    const cards = page.ids.entries.find('tr').length;
    slow.release(undefined);
    await turns();
    over(page);
    assert.equal(page.ids.notice.textContent, notice, name);
    assert.equal(page.ids.entries.find('tr').length, cards, name);
    assert.equal(page.requested.length, sent, name);
  }

  const polled = await steered();
  const reads = await late(polled, ['GET catalog', 'GET status'], 'GET values');
  polled.poll();
  assert.deepEqual(polled.lines().slice(-3), ['GET catalog', 'GET values', 'GET status']);
  await turns();
  await finish(polled, reads, 'poll');

  const previewed = await steered();
  const preview = await late(previewed, ['POST preview'], 'GET values');
  previewed.days.preview.onclick();
  await turns();
  assert.equal(previewed.lines().at(-1), 'POST preview');
  alive(previewed);
  previewed.poll();
  await turns();
  await finish(previewed, preview, 'preview');

  const saved = await steered();
  await saved.days.preview.onclick();
  const save = await late(saved, ['PUT values'], 'GET values');
  saved.days.save.onclick();
  await turns();
  assert.equal(saved.lines().at(-1), 'PUT values');
  alive(saved);
  saved.poll();
  await turns();
  await finish(saved, save, 'save');
  assert.doesNotMatch(saved.ids.notice.textContent, /Saved revision/);
  assert.equal(saved.ids.retry.hidden, true);
});

test("endedForGood", async () => {
  const page = await uncertain();
  const compare = revision(page, 3);
  page.reply(line => line === 'GET values' ? ROLE : undefined);
  page.poll();
  await turns();
  over(page);
  // The person is an administrator again, and nothing the old editor still holds may ask.
  page.reply(() => undefined);
  const sent = page.requested.length;
  await page.stir();
  for (const act of [page.days.preview.onclick, page.days.save.onclick, page.days.reset.onclick, page.days.restore.onclick,
    page.ids.retry.onclick, page.ids.history.onclick, page.ids.more.onclick, compare.onclick, page.client.refresh]) await act();
  await turns();
  assert.equal(page.requested.length, sent);
  over(page);
});

test("signedOutLeaves", async () => {
  for (const [line, act] of [['GET status', page => page.poll()], ['POST preview', page => page.days.preview.onclick()]]) {
    const page = await steered();
    page.reply(asked => asked === line ? EXPIRED : undefined);
    await act(page);
    await turns();
    over(page);
    assert.deepEqual(page.left, [401], line);
  }
});

test("stillRecovers", async () => {
  const READ_ONLY = {status: 403, error: {code: 'configuration.read_only'}};
  const STALE = {status: 412, error: {code: 'configuration.stale'}};
  const goesOn = async page => {
    page.reply(() => undefined);
    const sent = page.requested.length;
    page.poll();
    await turns();
    assert.deepEqual(page.lines().slice(sent), ['GET catalog', 'GET values', 'GET status']);
  };

  const refused = await steered();
  refused.reply(line => line === 'POST preview' ? READ_ONLY : undefined);
  await refused.days.preview.onclick();
  assert.match(refused.ids.notice.textContent, /^Read only\./);
  alive(refused);
  refused.reply(() => undefined);
  await turns();
  await refused.days.preview.onclick();
  for (const [answer, text] of [[READ_ONLY, /^Read only\./], [STALE, /^The target changed\./]]) {
    refused.reply(line => line === 'PUT values' ? answer : undefined);
    assert.equal(refused.off(refused.days.save), false);
    await refused.days.save.onclick();
    assert.match(refused.ids.notice.textContent, text);
    alive(refused);
    assert.equal(refused.off(refused.days.save), true);
    await turns();
    await refused.days.preview.onclick();
  }
  await goesOn(refused);

  const down = await steered();
  down.reply(() => DOWN);
  down.poll();
  await turns();
  assert.match(down.ids.fleet.textContent, /^Unknown/);
  alive(down);
  assert.equal(down.timers.size, 1);
  await goesOn(down);
  assert.match(down.ids.fleet.textContent, /^Saved revision 4\./);
  alive(down);

  const gone = await steered();
  const missing = /^The selected revision is no longer available\. Load the history and choose another\./;
  gone.reply(line => line === 'GET history/3' ? MISSING : undefined);
  await revision(gone, 3).onclick();
  await turns();
  assert.match(gone.ids.notice.textContent, missing);
  alive(gone);
  await goesOn(gone);
  await revision(gone, 3).onclick();
  gone.days.restore.onclick();
  gone.reply(line => line === 'POST preview' ? MISSING : undefined);
  await gone.days.preview.onclick();
  await turns();
  assert.match(gone.ids.notice.textContent, missing);
  alive(gone, '10');
  await goesOn(gone);

  const unnamed = await steered();
  unnamed.reply(line => line === 'GET values' ? {status: 404, error: {}} : undefined);
  unnamed.poll();
  await turns();
  assert.match(unnamed.ids.notice.textContent, /^Unknown\. Could not confirm/);
  alive(unnamed);
  await goesOn(unnamed);
});

test("leftThePage", async () => {
  const boosted = page => { page.root.isConnected = false; };
  /** Everything that may be pending when the reader leaves: what starts it, and the answer that comes after. */
  const pending = {
    'a poll that fails': [page => page.poll(), 'GET status', DOWN],
    'a poll that is denied': [page => page.poll(), 'GET status', ROLE],
    'a poll that succeeds': [page => page.poll(), 'GET status', undefined],
    'a history read': [page => page.ids.history.onclick(), 'GET history', undefined],
    'a comparison that is missing': [page => revision(page, 3).onclick(), 'GET history/3', MISSING],
    'a stale preview': [page => page.days.preview.onclick(), 'POST preview',
      {status: 412, error: {code: 'configuration.stale'}}],
  };
  for (const [name, [act, line, answer]] of Object.entries(pending)) {
    const page = await steered();
    const slow = hold();
    page.reply(asked => asked === line ? slow.reply : undefined);
    act(page);
    await turns();
    const sent = page.requested.length;
    assert.equal(page.lines().includes(line), true, name);
    boosted(page);
    slow.release(answer);
    await turns();
    await page.stir();
    assert.deepEqual(page.lines().slice(sent), [], name);
    assert.equal(page.timers.size, 0, name);
    assert.equal(page.listeners.size, 0, name);
  }

  // The refresh after a save.
  const saving = await steered();
  await saving.days.preview.onclick();
  const receipt = hold();
  saving.reply(line => line === 'PUT values' ? receipt.reply : undefined);
  saving.days.save.onclick();
  await turns();
  boosted(saving);
  receipt.release(undefined);
  await turns();
  assert.equal(saving.lines().at(-1), 'PUT values');
  assert.equal(saving.timers.size, 0);

  // htmx names each element that it removes. Only the root itself ends the editor, and then at once.
  const swapped = await steered();
  const cleanup = swapped.root.handlers['htmx:beforeCleanupElement'];
  cleanup({target: swapped.ids.settings});
  assert.equal(swapped.client.ended(), false);
  cleanup({target: swapped.root});
  assert.equal(swapped.timers.size, 0);
  assert.equal(swapped.listeners.size, 0);
  assert.equal(swapped.pageEvents.size, 0);

  // The control: the same failure on a page that is still there keeps polling.
  const stayed = await steered();
  const slow = hold();
  stayed.reply(line => line === 'GET status' ? slow.reply : undefined);
  stayed.poll();
  await turns();
  slow.release(DOWN);
  await turns();
  assert.equal(stayed.timers.size, 1);
  stayed.reply(() => undefined);
  const sent = stayed.requested.length;
  const [fire] = stayed.timers.values();
  await fire();
  assert.equal(stayed.requested.length, sent + 3);
});

test("every approved control comes from its descriptor and prints it as text", async () => {
  const {ids, days, flag, card, data} = await editor();
  const controls = data.catalog.descriptors.map(d => card(d.key).article).filter(node => [...node.find('input'), ...node.find('select')].length);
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

test("independent drafts survive a hidden row, tab changes and a detached panel", async () => {
  const {days, flag, ids, card} = await editor();
  days.type('12');
  ids.query.value = 'unfamiliar';
  ids.query.oninput();
  assert.equal(ids.entries.find('tr').find(row => row.dataset.key === 'test.window-days').hidden, true);
  card('test.unfamiliar').type('true');
  ids['history-tab'].onclick();
  assert.equal(ids.inventory.hidden, true);
  ids['settings-tab'].onclick();
  ids.close.onclick();
  assert.equal(ids.detail.find('article').length, 0);
  ids.clear.onclick();
  assert.equal(card('test.window-days').control.value, '12');
  assert.equal(card('test.unfamiliar').control.value, 'true');
  assert.equal(flag.control.value, 'true');
  assert.equal(ids.detail.find('article').length, 1);
});

test("catalog prose preserves identifiers, escapes and code and drops balanced destinations", async () => {
  const {data, client, days} = await editor();
  data.catalog.descriptors[0].description = '[**Check** [id]](/ref(a)) `a_b_c` \\*literal\\* ID_A_B <img>';
  await client.refresh();
  assert.match(days.article.textContent, /Check \[id\] a_b_c \*literal\* ID_A_B <img>/);
  assert.equal(days.article.find('img').length, 0);
});

test("definition-only revisions preserve typed false, zero, empty and explicit null", async () => {
  const page = await editor();
  const detail = page.data.detail;
  const current = page.data.values.values;
  detail.values = {'test.window-days': 7, removed: false, blank: '', explicit: null};
  Object.assign(current, {added: 0, blank: false, explicit: ''});
  const version = {key: 'test.window-days', before: {version: 1}, after: {version: 2}};
  const item = page.data.history.items.find(i => i.revision === 3);
  item.changes = [version, {...version, key: 'present', after: {version: 2, value: null}}];
  page.ids.history.onclick();
  await turns();
  const text = page.ids.revisions.textContent;
  assert.match(text, /1 definition change/);
  assert.match(text, /test.window-days: version 1 → 2/);
  assert.match(text, /present: Version 1 → Absent/);
  await revision(page, 3).onclick();
  const comparison = page.ids.comparison;
  assert.match(comparison.textContent, /removed: false → Not present/);
  assert.match(comparison.textContent, /added: Not present → 0/);
  assert.match(comparison.textContent, /blank: Empty text → false/);
  assert.match(comparison.textContent, /explicit: Absent → Empty text/);
  assert.equal(El.focused, comparison.find('h3')[0]);
  assert.equal(El.focused.scrolled, true);
  detail.values = {...current};
  await revision(page, 3).onclick();
  assert.match(comparison.textContent, /No saved value differences/);
  assert.equal(comparison.find('button').length, 0);
});

test("an older comparison cannot take focus or enable an undo after a newer selection", async () => {
  const slow = hold();
  const page = await editor(line => line === 'GET history/3' ? slow.reply : undefined);
  revision(page, 3).onclick();
  await turns();
  page.data.detail.revision = 2;
  page.data.detail.values = {};
  await revision(page, 2).onclick();
  const heading = El.focused;
  assert.match(heading.textContent, /Revision 2 compared with revision 4/);
  page.data.detail.revision = 3;
  page.data.detail.values = {'test.window-days': 10};
  slow.release(undefined);
  await turns();
  assert.equal(El.focused, heading);
  assert.equal(page.days.restore.hidden, true);
  assert.equal(page.ids.comparison.find('button').length, 0);
});

test("a changed definition or removed setting invalidates the old submit control", async () => {
  const {data, days, client, sent, off} = await editor();
  days.type('7');
  await days.preview.onclick();
  assert.equal(off(days.save), false);
  data.catalog.descriptors[0].label = 'Renamed';
  await client.refresh();
  assert.equal(off(days.save), true);
  assert.equal(days.control.value, '7');
  await days.preview.onclick();
  assert.equal(off(days.save), false);
  data.catalog.descriptors.shift();
  await client.refresh();
  await days.save.onclick();
  assert.equal(sent('PUT').length, 0);
});

for (const reset of ['reload', 'two heads', 'denial', 'older', 'changed cursor', 'failed detail']) {
  test('comparison survives history reset: ' + reset, async () => {
    const page = await steered();
    const {ids, data, client} = page;
    data.history.next_cursor = 'c1';
    await ids.history.onclick();
    await revision(page, 3).onclick();
    assert.equal(ids.comparison.parent.tag, 'li');
    if (reset === 'failed detail') {
      page.reply(line => line === 'GET history/2' ? DOWN : undefined);
      await revision(page, 2).onclick();
    }
    if (reset === 'older' || reset === 'changed cursor') {
      data['history?cursor=c1'] = {...data.history, ...data.head, items: []};
      if (reset === 'changed cursor') data['history?cursor=c1'].revision++;
      await ids.more.onclick();
      await turns();
      if (reset === 'older') assert.equal(ids.comparison.parent.tag, 'li');
      else assert.equal(ids.comparison.parent, ids.timeline);
    }
    if (!['two heads', 'denial'].includes(reset)) await ids.history.onclick();
    const attached = () => {
      assert.equal(ids.comparison.isConnected, true);
      assert.equal(ids.comparison.parent, ids.timeline);
      assert.equal(ids.comparison.children.length, 0);
      assert.doesNotMatch(ids.timeline.textContent, /null/);
    };
    if (!['two heads', 'denial'].includes(reset)) attached();
    for (let i = 0; i < (reset === 'two heads' ? 2 : 1); i++) {
      data.head.revision++;
      data.history.revision = data.head.revision;
      await client.refresh();
      await turns();
      attached();
      assert.ok(ids.fleet.textContent.includes('Saved revision ' + data.head.revision + '.'));
    }
    if (reset === 'denial') {
      page.reply(() => ROLE);
      await client.refresh();
      over(page);
    }
  });
}

for (const departure of ['ordinary', 'cached', 'swap']) {
  test('denial then departure: ' + departure, async () => {
    const page = await steered();
    page.reply(() => ROLE);
    await page.client.refresh();
    over(page);
    const alert = page.root.children[0];
    if (departure === 'swap') page.root.handlers['htmx:beforeCleanupElement']({target: page.root});
    else page.pageEvents.get('pagehide')(departure === 'cached' ? {persisted: true} : undefined);
    over(page);
    assert.equal(page.root.children[0], alert);
    assert.equal(page.pageEvents.size, 0);
  });
}

for (const persisted of [true, false]) {
  test('live pagehide retains reload only for a cached page: ' + persisted, async () => {
    const page = await editor();
    page.pageEvents.get('pagehide')({persisted});
    over(page);
    assert.deepEqual([...page.pageEvents.keys()], persisted ? ['pageshow'] : []);
  });
}

test('nested links and images preserve protected prose', async () => {
  const {fields} = await editor();
  for (const [input, expected] of [
    ['[a [b](http://in)](http://out)', 'a b'],
    ['![alt](http://img)', 'alt'],
    ['![**bold** [inner](http://in)](http://img)', 'bold inner'],
    ['[\x60code [x](y)\x60](http://out)', 'code [x](y)'],
    ['\\![escaped](http://out)', '!escaped'],
    ['[[b](http://in)] ![tag]', '[b] ![tag]'],
    ['[a *b **c** d*](http://out)', 'a b c d'],
    ['[**Check** [id]](/ref(a)) \x60a_b_c\x60 \\*literal\\* ID_A_B <img>', 'Check [id] a_b_c *literal* ID_A_B <img>']
  ]) assert.equal(fields.prose(input), expected, input);
});

for (const count of [5, 6]) {
  test('history and comparison disclosure at ' + count, async () => {
    const page = await editor();
    const {ids, data, days} = page;
    const keys = ['test.window-days', 'a', 'b', 'c', 'd', 'e'].slice(0, count);
    data.history.items[0].changes = keys.map(key => ({key, before: {value: 7}, after: {value: 14}}));
    data.detail.values = {...data.values.values, ...Object.fromEntries(keys.map(key => [key, 7]))};
    await ids.history.onclick();
    const check = (parent, label, tag) => {
      const details = parent.find('details');
      assert.equal(details.length, count > 5 ? 1 : 0);
      const container = details[0] ?? parent;
      if (details.length) {
        assert.ok(!container.open);
        assert.equal(container.getAttribute('open'), undefined);
        assert.equal(container.find('summary')[0].textContent, count + label);
      }
      assert.equal(container.children.filter(child => child.tag === tag).length, count);
      return container;
    };
    check(ids.revisions.find('li')[0], ' value changes', 'div');
    assert.match(days.article.textContent, /Last changed by .*Operator One/);
    await revision(page, 3).onclick();
    const lines = check(ids.comparison, ' value differences', 'p');
    assert.equal(El.focused.parent, ids.comparison);
    assert.equal(El.focused.textContent, 'Revision 3 compared with revision 4');
    assert.equal(El.focused.scrolled, true);
    ids['history-tab'].onclick();
    lines.find('button').find(b => b.textContent === 'Review undo for test.window-days').onclick();
    assert.equal(ids.inventory.hidden, false);
    assert.equal(El.focused, days.restore);
    data.detail.values = {...data.values.values};
    await revision(page, 3).onclick();
    assert.equal(ids.comparison.find('details').length, 0);
    assert.equal(ids.comparison.find('p')[0].textContent, 'No saved value differences.');
  });
}

for (const scenario of ['clean', 'dirty', 'both', 'obsolete']) {
  test('catalog notices for ' + scenario, async () => {
    const {days, ids, data, client, sent} = await editor();
    if (scenario !== 'clean') {
      days.type('7');
      await days.preview.onclick();
    }
    const descriptors = data.catalog.descriptors;
    if (scenario === 'obsolete') descriptors[0] = {...descriptors[0], ui_editable: false};
    else descriptors.shift();
    if (scenario === 'both' || scenario === 'obsolete') descriptors.splice(descriptors.findIndex(d => d.key === 'test.unfamiliar'), 1);
    await client.refresh();
    const expected = {
      clean: 'test.window-days disappeared.',
      dirty: 'test.window-days disappeared. Its previous draft cannot be submitted.',
      both: 'test.window-days disappeared. Its previous draft cannot be submitted. test.unfamiliar disappeared.',
      obsolete: 'test.window-days changed. The obsolete draft cannot be submitted. test.unfamiliar disappeared.'
    };
    assert.equal(ids.notice.textContent, expected[scenario]);
    await days.save.onclick();
    assert.equal(sent('PUT').length, 0);
  });
}

test('value cells render all five states, handle malformed rows and missing maps, and filter only visible value and unit', async () => {
  const page = await editor();
  const {ids, data, client, sent} = page;
  const rowByKey = key => ids.entries.children.find(tr => tr.dataset.key === key);
  const valueCellOf = key => rowByKey(key).children[3];

  // Default fixture omits running_values (older server) -> every row renders Unknown.
  for (const key of ['test.window-days', 'test.window-note', 'test.unfamiliar', 'test.limits', 'test.credential']) {
    assert.equal(valueCellOf(key).textContent, 'Unknown');
  }

  // Provide all five states, including zero, false, empty string and origins.
  data.status = {
    poll_seconds: 5,
    serving_boot_id: 'boot-a',
    instances: [{
      generation: data.head.generation,
      boot_id: 'boot-a',
      instance_id: 'server-a',
      observed_at: '2026-12-27T10:00:00Z',
      settings: {}
    }],
    running_values: {
      'test.window-days': {state: 'value', value: 14, origin: 'default'},
      'test.unfamiliar': {state: 'value', value: false, origin: 'explicit'},
      'test.window-note': {state: 'value', value: '', origin: 'unknown'},
      'test.limits': {state: 'set'},
      'test.credential': {state: 'masked'},
    }
  };
  await client.refresh();
  assert.match(ids.fleet.textContent, /Saved revision 4\. Values from server-a \(boot-a\) observed at 2026-12-27T10:00:00Z\./);
  assert.equal(valueCellOf('test.window-days').textContent, '14 days  · Default');
  assert.equal(valueCellOf('test.unfamiliar').textContent, 'false  · Explicit');
  assert.equal(valueCellOf('test.window-note').textContent, 'Empty text  · Source unknown');
  assert.equal(valueCellOf('test.limits').textContent, 'Set');
  assert.equal(valueCellOf('test.credential').textContent, 'Masked');

  // Verify zero hidden attributes, tooltips or aria-labels on Value cells.
  for (const tr of ids.entries.children) {
    const td = tr.children[3];
    assert.deepEqual(td.dataset, {});
    assert.equal(td.getAttribute('title'), undefined);
    assert.equal(td.getAttribute('aria-label'), undefined);
  }

  // Value filter matches visible value and unit only, trims whitespace, ignores origin and status labels, and issues zero requests.
  const requestsBefore = sent('GET').length;
  const visibleKeys = () => ids.entries.children.filter(tr => !tr.hidden).map(tr => tr.dataset.key);

  ids['value-filter'].value = '   ';
  ids['value-filter'].oninput();
  assert.equal(visibleKeys().length, 5);

  ids['value-filter'].value = '  14 DAYS  ';
  ids['value-filter'].oninput();
  assert.deepEqual(visibleKeys(), ['test.window-days']);

  ids['value-filter'].value = 'FALSE';
  ids['value-filter'].oninput();
  assert.deepEqual(visibleKeys(), ['test.unfamiliar']);

  for (const ignored of ['default', 'explicit', 'source unknown', 'masked', 'set', 'not set', 'unknown']) {
    ids['value-filter'].value = ignored;
    ids['value-filter'].oninput();
    assert.deepEqual(visibleKeys(), [], `query "${ignored}" must not match origin or status labels`);
  }
  assert.equal(sent('GET').length, requestsBefore);

  // Clear filters resets value-filter as well.
  ids.clear.onclick();
  assert.equal(ids['value-filter'].value, '');
  assert.equal(visibleKeys().length, 5);

  // Malformed entries (e.g. masked carrying value, invalid origin, unknown state, non-scalar) fail closed to Unknown.
  data.status.running_values = {
    'test.window-days': {state: 'masked', value: 14},
    'test.unfamiliar': {state: 'value', value: false, origin: 'bogus'},
    'test.window-note': {state: 'bogus'},
    'test.limits': {state: 'value', value: {nested: 1}, origin: 'default'},
    'test.credential': {state: 'not_set'},
  };
  await client.refresh();
  assert.equal(valueCellOf('test.window-days').textContent, 'Unknown');
  assert.equal(valueCellOf('test.unfamiliar').textContent, 'Unknown');
  assert.equal(valueCellOf('test.window-note').textContent, 'Unknown');
  assert.equal(valueCellOf('test.limits').textContent, 'Unknown');
  assert.equal(valueCellOf('test.credential').textContent, 'Not set');
});

test('alternating servers replace values and server identity at constant revision, and stale/ambiguous/failed polls clear labels', async () => {
  let failStatus = false;
  let mixedCatalog = false;
  const page = await editor((route, _, d) => {
    if (failStatus && route === 'GET status') return DOWN;
    if (mixedCatalog && route === 'GET catalog') return {data: {...d.catalog, ...d.head, revision: 999}};
  });
  const {ids, data, client, days} = page;
  const valueCellOf = key => ids.entries.children.find(tr => tr.dataset.key === key).children[3];

  data.status = {
    poll_seconds: 5,
    serving_boot_id: 'boot-a',
    instances: [{generation: data.head.generation, boot_id: 'boot-a', instance_id: 'server-a', observed_at: '2026-12-27T10:00:00Z', settings: {}}],
    running_values: {'test.window-days': {state: 'value', value: 14, origin: 'default'}}
  };
  await client.refresh();
  assert.match(ids.fleet.textContent, /server-a \(boot-a\) observed at 2026-12-27T10:00:00Z/);
  assert.equal(valueCellOf('test.window-days').textContent, '14 days  · Default');

  // Typing a draft and previewing leaves the live Value cell unchanged.
  days.type('7');
  await days.preview.onclick();
  assert.equal(valueCellOf('test.window-days').textContent, '14 days  · Default');

  // Alternating response from server-b at the SAME revision replaces both value and server identity.
  data.status = {
    poll_seconds: 5,
    serving_boot_id: 'boot-b',
    instances: [{generation: data.head.generation, boot_id: 'boot-b', instance_id: 'server-b', observed_at: '2026-12-27T10:05:00Z', settings: {}}],
    running_values: {'test.window-days': {state: 'value', value: 21, origin: 'explicit'}}
  };
  await client.refresh();
  assert.match(ids.fleet.textContent, /server-b \(boot-b\) observed at 2026-12-27T10:05:00Z/);
  assert.equal(valueCellOf('test.window-days').textContent, '21 days  · Explicit');

  // Unique stale server explains its readings are unavailable.
  data.status = {
    poll_seconds: 5,
    serving_boot_id: 'boot-b',
    instances: [{
      generation: data.head.generation, boot_id: 'boot-b', instance_id: 'server-b', observed_at: '2026-12-27T10:05:00Z',
      settings: {'test.window-days': {status: 'unknown', reason_code: 'expired'}}
    }],
    running_values: {'test.window-days': {state: 'unknown'}}
  };
  await client.refresh();
  assert.match(ids.fleet.textContent, /server-b \(boot-b\) last observed at 2026-12-27T10:05:00Z is stale; its readings are unavailable/);

  // Ambiguous identity clears the previous server label and explains why.
  data.status = {
    poll_seconds: 5,
    serving_boot_id: 'boot-b',
    instances: [
      {generation: data.head.generation, boot_id: 'boot-b', instance_id: 'server-b', observed_at: '2026-12-27T10:05:00Z', settings: {}},
      {generation: data.head.generation, boot_id: 'boot-b', instance_id: 'server-b2', observed_at: '2026-12-27T10:05:00Z', settings: {}}
    ],
    running_values: {'test.window-days': {state: 'unknown'}}
  };
  await client.refresh();
  assert.doesNotMatch(ids.fleet.textContent, /server-b/);
  assert.match(ids.fleet.textContent, /identity is ambiguous/);

  // Missing identity clears previous server label and explains why.
  data.status = {poll_seconds: 5, serving_boot_id: null, instances: [], running_values: {'test.window-days': {state: 'unknown'}}};
  await client.refresh();
  assert.match(ids.fleet.textContent, /identity is unavailable/);

  // Restore value, set value-filter to match, then trigger mixed-head exhaustion -> clears values and filter matches.
  data.status = {
    poll_seconds: 5,
    serving_boot_id: 'boot-a',
    instances: [{generation: data.head.generation, boot_id: 'boot-a', instance_id: 'server-a', observed_at: '2026-12-27T10:06:00Z', settings: {}}],
    running_values: {'test.window-days': {state: 'value', value: 14, origin: 'default'}}
  };
  await client.refresh();
  ids['value-filter'].value = '14';
  ids['value-filter'].oninput();
  assert.equal(ids.entries.children.filter(tr => !tr.hidden).length, 1);

  mixedCatalog = true;
  await client.refresh();
  assert.match(ids.fleet.textContent, /^Unknown\./);
  assert.doesNotMatch(ids.fleet.textContent, /server-a/);
  assert.equal(valueCellOf('test.window-days').textContent, 'Unknown');
  assert.equal(ids.entries.children.filter(tr => !tr.hidden).length, 0);
  mixedCatalog = false;

  // Failed status refresh (503) also clears values and server identity.
  await client.refresh();
  assert.equal(ids.entries.children.filter(tr => !tr.hidden).length, 1);
  failStatus = true;
  await client.refresh();
  assert.match(ids.fleet.textContent, /^Unknown\./);
  assert.equal(valueCellOf('test.window-days').textContent, 'Unknown');
  assert.equal(ids.entries.children.filter(tr => !tr.hidden).length, 0);
});

/** The text of a snapshot node, as the harness's own textContent joins it. */
const textOf = node => node.text + node.children.map(textOf).join(' ');

/** Everything of a node the page could let a reader or assistive technology see. */
const domSnapshot = node => ({tag: node.tag, text: node.text, attributes: {...node.attributes}, dataset: {...node.dataset},
  hidden: node.hidden, children: node.children.map(domSnapshot)});

/** The Value column's sort key for each row, and the row order ascending and descending by it (text, natural ties). */
const valueSortOrders = rows => {
  const keys = rows.map((tr, index) => ({index, key: tr.children[3].textContent.replace(/\s+/g, ' ').trim()}));
  const compare = (a, b) => a.localeCompare(b, undefined, {numeric: true, sensitivity: 'base'}) || a.index - b.index;
  return {keys: rows.map(tr => [tr.children[3].textContent, tr.dataset.key]),
    ascending: keys.slice().sort((a, b) => compare(a.key, b.key)).map(entry => entry.index),
    descending: keys.slice().sort((a, b) => compare(b.key, a.key)).map(entry => entry.index)};
};

test('two different hidden masked markers produce identical rendered DOM and filter outcomes', async () => {
  const ALPHA = 'hidden-marker-alpha', BETA = 'hidden-marker-beta';
  /** Delivers [marker] through every carrier of hidden data one reply can carry, beside a visible control. */
  async function runWith(marker) {
    const page = await editor();
    const {ids, data, client} = page;
    data.status = {
      poll_seconds: 5,
      serving_boot_id: 'boot-a',
      instances: [{generation: data.head.generation, boot_id: 'boot-a', instance_id: 'server-a', observed_at: '2026-12-27T10:00:00Z', settings: {
        // An instance reading of a key whose Value is masked, and of one whose Value is unknown.
        'test.credential': {status: 'unknown', reason_code: 'no_sample', actual: marker, source: 'unknown',
          startup_input: {state: 'observed', input_kind: 'environment', alias: null, value: marker}},
        'test.window-note': {status: 'unknown', reason_code: 'expired', actual: marker, source: 'unknown',
          startup_input: {state: 'observed', input_kind: 'environment', alias: 'TEST_NOTE', value: marker}}
      }}],
      running_values: {
        'test.window-days': {state: 'value', value: 14, origin: 'default'},
        'test.credential': {state: 'masked'},
        'test.limits': {state: 'masked', hidden: marker, value: marker},
        'test.window-note': {state: 'unknown'},
        'test.unfamiliar': {state: 'unrecognized', value: marker, origin: marker},
        'test.uncatalogued-hidden': {state: 'value', value: marker, origin: 'explicit'}
      }
    };
    await client.refresh();
    const rows = ids.entries.children;
    const table = {
      rows: rows.map(domSnapshot),
      fleet: ids.fleet.textContent, count: ids.count.textContent, notice: ids.notice.textContent,
      actionNames: rows.map(tr => tr.children[4].find('a')[0].attributes['aria-label']),
      filterLabel: ids['value-filter'].attributes['aria-label'],
      sort: valueSortOrders(rows)
    };
    const queries = {};
    for (const q of [ALPHA, BETA, '14 days']) {
      ids['value-filter'].value = q;
      ids['value-filter'].oninput();
      queries[q] = {keys: rows.filter(tr => !tr.hidden).map(tr => tr.dataset.key), count: ids.count.textContent};
    }
    return {table, queries};
  }
  const a = await runWith(ALPHA), b = await runWith(BETA);
  // Every carrier withholds its marker and renders its closed state; the control keeps its value.
  const valueCells = run => Object.fromEntries(run.table.rows.map(row => [row.dataset.key, textOf(row.children[3])]));
  assert.deepEqual(valueCells(a), {
    'test.window-days': '14 days  · Default', 'test.window-note': 'Unknown', 'test.unfamiliar': 'Unknown',
    'test.limits': 'Unknown', 'test.credential': 'Masked'
  });
  assert.deepEqual(valueCells(b), valueCells(a));
  // Two replies that differ only in hidden markers render the same table, names and sort orders.
  assert.deepEqual(a.table, b.table);
  for (const marker of [ALPHA, BETA]) {
    assert.equal(JSON.stringify([a.table, b.table]).includes(marker), false, `${marker} must not reach the table, its attributes or names`);
    assert.deepEqual(a.queries[marker].keys, [], `${marker} must match no row`);
    assert.deepEqual(b.queries[marker].keys, [], `${marker} must match no row`);
    assert.equal(a.queries[marker].count, '0 of 5 settings');
    assert.equal(b.queries[marker].count, '0 of 5 settings');
  }
  // The positive control stays visible and findable.
  for (const run of [a, b]) {
    assert.deepEqual(run.queries['14 days'].keys, ['test.window-days']);
    assert.equal(run.queries['14 days'].count, '1 of 5 settings');
  }
});
