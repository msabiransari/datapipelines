(() => {
  'use strict';
  const root = '/api/system/v1/admin/configuration/';
  const sameHead = (a, b) => a.generation === b.generation && a.revision === b.revision;

  /** What both writes send: the session's token and the revision that the proposal was made from. */
  const signed = ({ tag }) => ({ 'DP-CSRF-Token': window.DpCsrf.token(), 'Content-Type': 'application/json', 'If-Match': tag });
  const writes = {
    preview: proposal => ({ method: 'POST', headers: signed(proposal), body: proposal.body }),
    values: proposal => ({ method: 'PUT', headers: { ...signed(proposal), 'Idempotency-Key': proposal.operation }, body: proposal.body })
  };

  /** The only answers that end the editor: no session, no right to configure, and a person left with neither that nor a workspace. */
  const denial = ({ status, code }) => status === 401 || status === 403 && code !== 'configuration.read_only' ||
    status === 404 && code === 'workspace.not_found';

  /** Every answer of the editor is read here, so [guard] learns of a denial even when nobody waits for that answer any more. */
  async function request(guard, path, proposal) {
    guard.check();
    const { headers, ...init } = proposal ? writes[path](proposal) : { method: 'GET' };
    const response = await fetch(root + path, {
      credentials: 'same-origin', mode: 'same-origin', redirect: 'error', cache: 'no-store',
      ...init, headers: { Accept: 'application/json', ...headers }
    });
    window.DpSession.leaveIfSignedOut(response);
    const payload = await response.json().catch(() => ({}));
    if (!response.ok) {
      const error = Object.assign(new Error('Configuration request failed'), {
        ...payload.error, status: response.status, correlation: payload.correlation_id
      });
      if (denial(error)) guard.deny();
      throw error;
    }
    guard.check();
    if (!payload.data) throw new Error('Missing response');
    return { data: payload.data, tag: response.headers.get('ETag') };
  }

  /**
   * One editor's traffic. It is over, for good, after a denial, after [stop], and once [attached] says that the page is gone:
   * then nothing is sent, no timer is armed and no answer is handed on.
   */
  function create(onRead, onFailure, onDenied, attached) {
    let over = false;
    let sequence = 0;
    let timer;
    let running = false;
    let uncertain;
    let last;

    function ended() {
      if (!over && !attached()) stop();
      return over;
    }

    function check() {
      if (ended()) throw new Error('The editor has ended');
    }

    function deny() {
      if (ended()) return;
      stop();
      onDenied();
    }

    const ask = (path, proposal) => request({ check, deny }, path, proposal);

    async function refresh() {
      if (ended()) return;
      const order = ++sequence;
      clearTimeout(timer);
      let delay = last?.status.poll_seconds ?? 5;
      try {
        for (let attempt = 0; attempt < 3; attempt++) {
          const [catalog, values, status] = await Promise.all(['catalog', 'values', 'status'].map(path => ask(path)));
          if (order !== sequence) return;
          if (!sameHead(catalog.data, values.data) || !sameHead(values.data, status.data)) continue;
          if (last && last.values.generation === values.data.generation && last.values.revision > values.data.revision) continue;
          if (!values.tag || values.tag.startsWith('W/')) throw new Error('Missing strong tag');
          last = { catalog: catalog.data, values: values.data, status: status.data, tag: values.tag };
          delay = status.data.poll_seconds;
          onRead(last);
          return;
        }
        throw new Error('Inconsistent revision');
      } catch (error) {
        if (!ended() && order === sequence) onFailure(error);
      } finally {
        if (!ended() && order === sequence && running && !document.hidden) timer = setTimeout(refresh, delay * 1000);
      }
    }

    function visibility() {
      if (document.hidden) {
        ++sequence;
        clearTimeout(timer);
      } else {
        refresh();
      }
    }

    function stop() {
      over = true;
      running = false;
      ++sequence;
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', visibility);
      uncertain = null;
      last = null;
    }

    async function save(proposal) {
      check();
      if (proposal) {
        if (uncertain) throw new Error('A save still needs confirmation');
        uncertain = { ...proposal, operation: crypto.randomUUID() };
      }
      if (!uncertain) throw new Error('No pending operation');
      ++sequence;
      clearTimeout(timer);
      try {
        const answer = await ask('values', uncertain);
        uncertain = null;
        return answer.data;
      } catch (error) {
        if (error.status < 500) uncertain = null;
        throw error;
      }
    }

    return {
      start() {
        running = true;
        document.addEventListener('visibilitychange', visibility);
        if (!document.hidden) return refresh();
      },
      stop, refresh, save, ended,
      canRetry: () => Boolean(uncertain),
      preview: proposal => ask('preview', proposal),
      history: cursor => ask('history' + (cursor ? '?cursor=' + encodeURIComponent(cursor) : '')),
      detail: revision => ask('history/' + encodeURIComponent(revision))
    };
  }
  window.ConfigurationClient = { create, sameHead };
})();
