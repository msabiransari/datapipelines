const UUID = /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/;
const FAMILIES = new Set(["pipelines", "templates", "dashboards", "visualizations", "parameter-sets", "pages"]);

/** A first-party REST adapter; source validation and safe destinations stay outside the widget. */
export function restTreeSource(family, fetchPage = fetch) {
  if (!FAMILIES.has(family)) throw new Error("Unknown tree source");
  async function request(parent, query, cursor, options, signal) {
    const root = options.root || "";
    const path = parent === null ? root : parent.replace(/^folder:/, "");
    const parameters = new URLSearchParams({ root });
    if (query !== null) parameters.set("q", query); else parameters.set("parent", path);
    if (cursor !== null) parameters.set("cursor", cursor);
    const workspace = options.context?.workspace;
    if (family === "pages" && !UUID.test(workspace)) throw new Error("Missing Pages workspace");
    const endpoint = family === "pages" ? `/api/system/v1/workspaces/${workspace}/pages` : `/api/v1/${family}`;
    const response = await fetchPage(`${endpoint}/tree${query === null ? "" : "/search"}?${parameters}`, {
      signal, credentials: "same-origin", cache: "no-store", headers: { Accept: "application/json" },
    });
    if (!response.ok || !response.headers.get("content-type")?.includes("application/json")) {
      const error = new Error("Could not load tree");
      if (response.status === 401 || response.status === 403 || (response.status === 400 && cursor !== null)) {
        error.message = "Navigation context changed. Retry to reload."; error.resetTree = true;
      } else if (response.status === 400) {
        // #513: the search-length refusal names the limit. The sentence is BUILT here from the
        // envelope's number — the server's message string is never shown — and a body that
        // cannot be read or does not carry a usable limit stays the generic refusal.
        try {
          const body = await response.json();
          const limit = Number(body?.error?.details?.limit);
          if (body?.error?.code === "request.query_too_long" && Number.isInteger(limit) && limit > 0) {
            error.message = `Search terms are limited to ${limit} characters.`; error.notice = true;
          }
        } catch (_) { /* unreadable body: the generic error stands */ }
      }
      throw error;
    }
    const envelope = await response.json(); const data = envelope?.data;
    if (envelope.schema_version !== 1 || !data || data.family !== family || data.root !== root ||
        data.parent !== (query === null ? path : root) || data.query !== query || data.workspace_id !== options.context?.workspace ||
        data.mode !== (query === null ? "browse" : "search") || typeof data.view_token !== "string" || !Array.isArray(data.nodes)) {
      const error = new Error("Navigation context changed. Retry to reload."); error.resetTree = true; throw error;
    }
    const nodes = data.nodes.map(node => {
      if (family === "pages") {
        if (node.kind === "artifact" ? !safeHref(node.href, family, workspace, node.resource_id) : node.kind !== "folder" || node.href != null) {
          throw new Error("Invalid Page destination");
        }
      }
      if (family !== "pages" && node.href !== null && node.href !== undefined && !safeHref(node.href, family, workspace, node.resource_id)) throw new Error("Invalid navigation destination");
      return { key: node.key, parentKey: node.parent_key, kind: node.kind, name: node.name, path: node.path,
        hasChildren: node.has_children, match: node.match, resourceId: node.resource_id, href: node.href,
        version: node.version, draftVersion: node.draft_version, needsReview: node.needs_review };
    });
    return { nodes, nextCursor: data.next_cursor,
      identity: { root, parent, query, mode: data.mode }, context: { workspace: data.workspace_id, viewToken: data.view_token } };
  }
  return {
    loadChildren(parent, cursor, context, signal) { return request(parent, null, cursor, context, signal); },
    search(query, cursor, context, signal) { return request(null, query, cursor, context, signal); },
  };
}

/** Only canonical relative family destinations; no scheme, authority, fragment or control characters. */
export function safeHref(href, family, workspace, resourceId) {
  if (family === "pages") {
    return UUID.test(workspace) && UUID.test(resourceId) && href === `/pages-admin/${workspace}/pages/${resourceId}`;
  }
  if (typeof href !== "string" || !href.startsWith(`/${family}/`) || /[\\\s#?]/.test(href)) return false;
  try {
    return href.split("/").every(part => {
      const decoded = decodeURIComponent(part);
      return decoded !== "." && decoded !== ".." && !/[\\/\s\x00-\x1f\x7f]/.test(decoded);
    });
  } catch { return false; }
}
