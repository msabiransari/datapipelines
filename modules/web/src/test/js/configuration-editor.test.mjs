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
  const window = {DpCsrf: {token: () => "csrf"}};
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

test("catalog controls retain literal examples and use the real protocol documents", async () => {
  const js = new URL('../../main/resources/static/js/', import.meta.url);
  const resources = new URL('../../../../application/src/test/resources/configuration/commands/', import.meta.url);
  const sample=name=>JSON.parse(readFileSync(new URL(name + ".json", resources), "utf8"));
  const data={catalog:sample("catalog"), values:sample('values'), history:sample('history'), preview:sample('preview')};
  const head={generation:data.values.generation, revision:data.values.revision};
  data.preview={...data.preview,...head};
  data.status={...head, poll_seconds:5, serving_boot_id:'me',instances:[{boot_id:'me',settings:{}}]};
  const first=data.catalog.descriptors[0];
  const other={...first, key:'test.unfamiliar',label:'unfamiliar',type:'boolean',label:'<script>alert(1)</script>', constraints:{}};
  data.catalog.descriptors.push(other);
  data.values.values[other.key]=false;
  const status={actual:14, status:"applied",startup_input:{value:14}};
  data.status.instances[0].settings[first.key]=status;
  let requested=[];
  class El {
    constructor(tag){this.tag=tag;this.children=[];this.childNodes=this.children;this.options=this.children;this.dataset={};this.value='';this.isConnected=true;this.textContent='';this.handlers={};}
    setAttribute(k,v){this[k]=v}
    removeAttribute(k){delete this[k]}
    replaceChildren(...args){this.children.length=0;this.append(...args)}
    append(...nodes){this.children.push(...nodes)}
    querySelector(selector){if(selector.startsWith('#')) return ids[selector.slice(1)]; return this.children.find(x=>x.tag===selector)}
    querySelectorAll(){return this.actions??=Array.from({length:4},()=>new El('button'))}
    addEventListener(event,f){this.handlers[event]=f}
    focus(){this.focused=true}
    remove(){}
    checkValidity(){return true}
  }
  const ids=Object.fromEntries([...readFileSync(new URL("../../main/resources/templates/admin/configuration.html", import.meta.url), "utf8").matchAll(/\bid="(.*?)"/g)].map(m=>[m[1],new El('div')]));
  for(const e of Object.values(ids)) e.content={cloneNode:()=>new El('template')};
  const document={hidden:false,createElement:type=>new El(type),getElementById:id=>ids[id],addEventListener(){},removeEventListener(){}};
  const window={DpCsrf:{token:()=>'csrf'},addEventListener(){}};
  const box={window,document,clearTimeout(){},setTimeout(){},crypto:{randomUUID},
    async fetch(path,options){
      const key=path.split('/').pop();
      requested.push([key,options]);
      const reply=options.method==='PUT'?sample('receipt'):data[key];
      return {ok:true,status:200,headers:{get:()=>'"abc"'},json:async()=>({data:reply})};
    }};
  for(const kind of ['client','fields','editor'])runInNewContext(readFileSync(new URL('configuration-' + kind + '.js', js), 'utf8'),box);
  await setImmediate();
  assert.deepEqual(ids.settings.children.filter(el=>el.actions).map(el=>el.dataset.key),[first.key,other.key]);
  assert.equal(ids.settings.children[2].querySelector('h2').textContent,other.label);
  assert.equal(ids.settings.children[2].querySelector("label").children[0].value,false);
  const article=ids.settings.children[0];
  assert.ok(article, ids.notice.textContent);
  assert.ok(article.actions, ids.notice.textContent);
  const field=article.querySelector("label").children[0];
  field.value='7';
  field.handlers.input();
  await article.actions[2].onclick();
  assert.equal(article.actions[3].disabled,false,ids.notice.textContent);
  await article.actions[3].onclick();
  assert.equal(requested.filter(([_,init])=>init.method==='PUT').length,1);
});
