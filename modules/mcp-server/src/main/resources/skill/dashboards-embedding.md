---
area: dashboards
layer: reference
purpose: Embedding a released dashboard in a host page outside this app — the dashboard key, the page, the datapipelines-dashboard client's one script and one stylesheet, the theme, the fonts, the host hooks and the lifecycle.
---

# Embed a dashboard in a page you own

An embedded dashboard is your page loading the datapipelines-dashboard client — one script and one
stylesheet — while the data flows through the host's own relay, which holds a `dashboard` key on the
server — never in the page. This reference is the page side; the relay is the `dashboards-relay`
reference. The working example is `examples/dashboard-embed/` (static HTML plus `embed.js`).
Embedding is the step AFTER a release: the authoring loop ends at "GREEN tests, awaiting review", and
nothing here changes what you author.

## The key and the folders

- Only a RELEASED dashboard embeds. The key never names a version, so the page shows the current
  release and nothing before a person releases it — and never a draft. When the visualization tests
  are GREEN you say the dashboard is ready for review; the embed comes after that release.
- The credential is a `dashboard` kind key, minted on the Keys page by a workspace admin (a super
  admin outside the workspace) and bound to a folder of the dashboard name space with the
  `dashboard.key.bind` verb — a folder prefix such as `acme/finance/` or the root `/`. The key
  grants the four runtime routes on the dashboards its folders cover and nothing else; a dashboard
  its folders do not cover answers exactly like a missing one. Ask for the mint and the bind by
  naming the folder; you never see, handle or transcribe the key.

## The transport

The page talks only to the host's relay, under the relay's base path; the relay adds the key and talks to
Datapipelines. In relay mode the client sends `credentials: "same-origin"` and no anti-forgery header of its own,
so the host adds its sign-in through the host hooks below. Build the relay by the `dashboards-relay` reference,
which holds its rules, its algorithm and the checking tool.

## Who is asking

A value chosen in a browser is a request, never proof. The relay decides who may open a dashboard; when the rows
must differ per person, the relay also sends the person's id as `DP-End-User-Id` and the dashboard's pipelines read
it as `end_user_id` — the `dashboards-end-user` reference is how to build such a dashboard.

## Theme and stylesheet

Read this before you write the host page.

- One stylesheet, `/css/datapipelines.css`. It carries the light theme and every design token the
  dashboard reads; the host defines none. Its rules apply only inside the elements handed to the
  runtime (`container`, `parametersContainer`), which the runtime marks with the class `dp-scope`:
  the host's own elements, fonts, margins and custom properties are not touched, and no token is
  defined outside those elements.
- Another theme: add `/css/datapipelines-theme-<name>.css` after the client's stylesheet (the
  names: `auto`, `dark`, `forest`, `healthcare`, `minimal`, `ocean`, `professional`, `saas`) and
  set `data-theme="<name>"` on EACH element handed to the runtime. The sheet does nothing without
  the attribute, so the theme changes at run time by changing the attribute alone (load the sheet
  first; remove the attribute for light): cards and charts follow together. Two dashboards on one
  page may carry two themes.
- The container itself takes the theme's background, text colour and font. For your own
  background, write a rule on your element by its id.
- Sizes inside the dashboard are in px: your page's root font size does not change it.
- Your page's rules still reach in where the client sets nothing: a rule on a bare element name
  (`table`, `td`, `svg`, `span`, `label`, `select`, `input`, `button`) or on `*` also applies inside
  the dashboard. Scope such rules to your own containers.
- Two font family names (`Noto Sans`, `JetBrains Mono`) and three animation names
  (`app-progress-slide`, `app-enter`, `dp-card-busy`) are defined for the whole page; do not reuse
  them for something else.
- The fonts are served from the datapipelines origin with the header that lets any page use them:
  the host hosts no font file. The stylesheet names them by addresses relative to itself, so a page
  that loads the files through the relay gets them through the relay too. A page with a
  Content-Security-Policy names the origin it loads the files from in `font-src` beside `script-src`
  and `style-src`; no `'unsafe-inline'` is needed.
- Browsers: Chrome 123, Firefox 120, Safari 17.5 or later.

## The page

- Two files, public (no key, no sign-in), loaded from the datapipelines origin or through the relay
  under its base path (the relay's rule S1): the stylesheet `/css/datapipelines.css` in the page's
  head, and the script `/js/datapipelines.js` as one plain script tag before your boot code. Never
  copy them into the host's build. The script is the whole client: the chart engine that
  draws every chart, the runtime `DatapipelinesDashboard`, the charts' interaction layer (tooltip,
  highlight, legend switch, keyboard) and the `chart`, `table` and `kpi` kinds' adapters, each
  registering its kind at load, before init. A new chart type arrives inside the same file: the
  page does not change. The example page `examples/dashboard-embed/index.html` is that page. The
  per-file URLs the app's own pages load (`/js/js-rendered/<name>`, `/js/datapipelines-dashboard.js`
  and the others) still answer; a host page needs none of them.
  The runtime refuses at bootstrap a renderer no loaded script registered (`renderer.unsupported`)
  and a pinned visualization that needs a different major (`renderer.version_mismatch`).
- A host that does not load `/css/datapipelines.css` at all and brings its own stylesheet must
  define at least `--dashboard-row-unit` (the composite's row unit); a `--chart-*` token it leaves
  undeclared draws its default, and a value that token may not hold draws its default with a
  `chart.token-refused` warning naming it. With the client's stylesheet loaded, a host may set its
  own `--chart-*` tokens on the board container.
- Two elements: the board container and — when the dashboard has a parameter set — a parameters
  pane. Build the composite adapter and init:

  ```js
  var adapter = DatapipelinesDashboard.adapters(container, { parametersContainer: paramsEl });
  var instance = DatapipelinesDashboard.init({
    server: { credentials: { proxyBaseUrl: "https://app.example/dp" } },  // the relay's origin and base path
    dashboard: { id: DASHBOARD_ID, version: "released" },
    container: container,
    adapter: adapter,
    host: {
      requestHeaders: () => ({ "X-Your-Anti-Forgery": token }),  // the host's own sign-in, one request at a time
      locale: "en-GB",
      onSessionEnded: () => signInAgain(),
    },
  });
  await instance.ready;
  ```

  `credentials` is `"session"` or `{ proxyBaseUrl }`; in relay mode the relay's base is the only base
  used, and `baseUrl` may be omitted. There is no `charts` option: `init` given one throws
  `init.invalid` ("charts is no longer an option: charts are drawn by the datapipelines client
  library"). `init` refuses `init.version_unsupported` (the version is
  neither `"released"` nor a positive integer) and throws `DashboardAlreadyMounted` when the
  container already hosts an instance — never init twice on one container. `dispose()` on teardown;
  after disposal the same container may host a fresh init.
- The host page carries exactly two values as data attributes: `data-dp-proxy-base` (the relay's
  origin and base path) and `data-dp-dashboard-id` — the dashboard's `id` from `dashboards_get` (or
  the listing), a UUID, never the name. Import and promotion keep the id, so the host keeps it as a
  setting per environment.
- The composite adapter is the default and is enough for most hosts. Write your own only when you
  need your own grid, controls or renderer — `init` refuses an adapter missing any of the twelve
  functions: `mountLayout` (build the grid), `mountVisualization` (place one card),
  `renderParameters` (draw the parameter form), `readSelections` (current parameter values),
  `onEdit` (open edit), `onCommit` (apply parameters), `onAction` (run a board action),
  `renderData` (draw one visualization's rows), `renderStatus` (empty, error, stale),
  `notify` (deliver a notification), `resize` (respond to layout changes), `dispose` (unmount all
  of it). A custom renderer kind registers before init with
  `DatapipelinesDashboard.registerRenderer({ kind, version, create })`.
- The client is DOM-only — one script, no dependencies, a container element. In React, Angular,
  Vue or server-rendered HTML: init when the component mounts, `dispose()` when it unmounts, keep
  the container element stable between the two, and never re-render the container's children
  yourself.
- A page with a Content-Security-Policy names the origin it loads the two files from in `script-src`,
  `style-src` and `font-src`, and the relay's origin in `connect-src`; nothing else. The client writes
  no inline style and no markup string, so no `'unsafe-inline'` is needed.

## Host hooks

`init` takes one optional `host` object; every member is optional. Each is read once at init; a wrong
type, an unknown member, or an invalid `locale`/`timeZone` is `init.invalid` naming the member.

- **How the client reaches the relay with the person's sign-in.** `requestHeaders(request)` is called
  before every request with `{ kind, method, url }` and returns the extra headers (or a promise of
  them); `fetch(url, init)` replaces the browser's fetch. A returned name starting with `dp-`, or
  `Accept`/`Content-Type`, or a non-string value, refuses that request with `host.header_refused`; a
  hook that throws or rejects fails it with `host.hook_failed`. `credentials` is the relay-mode
  `credentials` (`"same-origin"` by default; `"include"` or `"omit"` are the choices), refused in
  session mode.
- **Language and time zone.** `locale` and `timeZone` drive every number and date the table, the KPI
  card and the parameter controls write; `formatNumber(value, spec)` and `formatDate(value, spec)`
  replace the formatter itself. A calendar date is never shifted by `timeZone`.
- **What happens when the sign-in ends.** `onSessionEnded({ status, code, kind })` is called once when
  any route answers 401; the cards go stale and nothing is sent until `recover("retry")` reloads the
  configuration. Without the hook the client publishes a `host.session_ended` notification.
- **Reload.** `reload()` runs where the client reloads today; the default is `location.reload()`.
- **Everything else.** `onNotification(notification)` receives every notification (`options.onNotification`
  is the same hook — give one); `log({ level, code, message })` receives the client's diagnostic lines
  (default: the console); `openLink(url, info)` runs for every link the client would follow (none
  today). The chart engine's own text does not follow the hooks in this version.

## What goes wrong

Every code the four runtime routes, the stream, the client and the relay can answer — with status,
`details`, both texts and what each side does with it — is the `dashboards-errors` reference; this
section is only the page-level symptoms. What the relay itself can get wrong is the `dashboards-relay`
reference.

- `init.version_unsupported` — the version is neither `"released"` nor a positive integer.
- `DashboardAlreadyMounted` — the container already hosts an instance; dispose first.
- `init.invalid` naming `charts` — remove the option; the client draws the charts.
- `renderer.unsupported` / `renderer.version_mismatch` — fix the script tag, not the code: load
  `/js/datapipelines.js` before init.
- A chart card in error, with a browser console line saying the chart engine is not loaded — the
  page loads the runtime's own file without the engine; load `/js/datapipelines.js` instead.
- Text in a fallback font, with a browser console line refusing a font — the page's
  Content-Security-Policy leaves the datapipelines origin out of `font-src`.
- A rejected `ready` — the rejection is the runtime's one error type: `code` (the stable reason),
  `message`, `retryable` and `details` (possibly empty); it carries no step field. A bootstrap
  failure is ALSO published as a `bootstrap` notification — `{ scope: "bootstrap"`, `severity`,
  `code`, `message`, `retryable`, `recover`, `configurationStale }` — to the `onNotification`
  option, which the example does not install; a failed bootstrap disposes the instance, so a retry
  is a fresh `init` on a clean container.
- The relay's own 404 (`proxy.not_found`) — the path is outside the four routes, the id is not the
  dashboard's id, or the host's rule refuses this person.
- A server 404 on a valid route — the key's folder binding does not cover this dashboard; an
  unbound dashboard is served to no key.
- Streams refused with 429 — streams are counted by the visitor when the relay sends each visitor's
  `DP-End-User-Id`: at most 6 a visitor and 500 for the key. Without the header all the key's streams
  share one limit of 50. `error.details.scope` names the limit: `end_user` (let this visitor try
  again), `key` (the application is at capacity: raise the setting or add an instance) or `user`.
  Every visitor shares the key's request rate, so use one key per host application.
- `host.session_ended` — a route answered 401; the sign-in ended. Sign the person in again and call
  `instance.recover("retry")`.
- `transport.stalled` — a stream delivered nothing for three heartbeats; a hop between the page and
  Datapipelines is holding or cutting the stream.
- `host.hook_failed` / `host.header_refused` — a host hook threw or returned a header the client will
  not send; fix the hook.
- `transport.bad_answer` — a non-2xx answer that is not an error envelope; a hop in front is
  rewriting the body.

## Who does what

| Side | Does |
| ---- | ---- |
| The agent | authors and validates the dashboard, runs its visualization tests to GREEN, writes the host page (the two data attributes, the client's stylesheet and script), builds the relay in the host application's backend by the `dashboards-relay` reference, with its tests, and names the settings a person must fill and the folder to bind. |
| The person | releases the dashboard, mints and binds the key, puts it into the host's secret configuration, and deploys. |

The agent never calls its own work live.
