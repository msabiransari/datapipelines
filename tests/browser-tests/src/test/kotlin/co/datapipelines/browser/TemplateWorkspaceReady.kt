package co.datapipelines.browser

import com.microsoft.playwright.Page

/**
 * The template workspace is LIVE, not just painted (#1263). Its markup (`.tw-root`, the tab buttons, the panes) is
 * server-rendered and visible before `template-editor/workspace.js` has been fetched and mounted by the page-script
 * loader; the tab buttons' delegated click listener is bound only by that mount (`arm()`), which sets the root's
 * `__twWired` flag as it binds. A tab click in the window between the two is dropped, the pane never unhides, and the
 * case times out at 90 s — the gate red of 2026-12-11. A boosted arrival (a catalog row's click) and a full
 * `page.navigate` both have the window: the loader mounts asynchronously either way.
 *
 * A case that clicks a tab, or otherwise needs the tab glue, calls [wait] after `.tw-root` is there. A case that
 * only reads server-rendered markup does not need it. The pipeline workspace's equivalent is its
 * `.pe-root[data-pe-runtime-epoch]` / `window.__peInstance` wait (#469).
 */
object TemplateWorkspaceReady {
    /** Waits until the current page's `.tw-root` has its tab listener bound. */
    fun wait(page: Page) {
        page.waitForSelector(".tw-root")
        page.waitForFunction("() => document.querySelector('.tw-root')?.__twWired === true")
    }
}
