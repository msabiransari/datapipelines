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

  async function request(path, proposal) {
    const { headers, ...init } = proposal ? writes[path](proposal) : { method: 'GET' };
    const response = await fetch(root + path, {
      credentials: 'same-origin', mode: 'same-origin', redirect: 'error', cache: 'no-store',
      ...init, headers: { Accept: 'application/json', ...headers }
    });
    window.DpSession.leaveIfSignedOut(response);
    const payload = await response.json().catch(() => ({}));
    if (!response.ok) {
      throw Object.assign(new Error('Configuration request failed'), {
        status: response.status, ...payload.error, correlation: payload.correlation_id
      });
    }
    if (!payload.data) throw new Error('Missing response');
    return { data: payload.data, tag: response.headers.get('ETag') };
  }

  function create(onRead, onFailure) {
    let sequence = 0;
    let timer;
    let running = false;
    let uncertain;
    let last;

    async function refresh() {
      const order = ++sequence;
      clearTimeout(timer);
      let delay = last?.status.poll_seconds ?? 5;
      try {
        for (let attempt = 0; attempt < 3; attempt++) {
          const [catalog, values, status] = await Promise.all(['catalog', 'values', 'status'].map(path => request(path)));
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
        if (order === sequence) onFailure(error);
      } finally {
        if (order === sequence && running && !document.hidden) timer = setTimeout(refresh, delay * 1000);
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
      running = false;
      ++sequence;
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', visibility);
      uncertain = null;
      last = null;
    }

    async function save(proposal) {
      if (proposal) {
        if (uncertain) throw new Error('A save still needs confirmation');
        uncertain = { ...proposal, operation: crypto.randomUUID() };
      }
      if (!uncertain) throw new Error('No pending operation');
      ++sequence;
      clearTimeout(timer);
      try {
        const answer = await request('values', uncertain);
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
      stop, refresh, save,
      canRetry: () => Boolean(uncertain),
      preview: proposal => request('preview', proposal),
      history: cursor => request('history' + (cursor ? '?cursor=' + encodeURIComponent(cursor) : '')),
      detail: revision => request('history/' + encodeURIComponent(revision))
    };
  }
  window.ConfigurationClient = { create, sameHead };
})();
