package co.datapipelines.browser

import io.kotest.matchers.collections.shouldBeEmpty

/**
 * Compares every entry of the page with the installed definition and with the installed public manual, by exact ID, and
 * follows the help link of a setting to where the linked page shows it.
 */
internal object ConfigurationEditorHelpChecks {
    fun agree(editor: ConfigurationEditorPage) {
        editor.page.selectOption("#visibility", "all")
        (editor.page.evaluate(DIFFERENCES) as List<*>).shouldBeEmpty()
    }

    /**
     * Follows the help link of each setting, as the administrator does, and waits for the linked page to show that setting:
     * the element of the link's anchor prints the key, is the target of the fragment, and sits under the centre of each of its
     * line boxes. The signed-in manual has no script that corrects where a fragment rests, so the page is measured as the
     * browser left it.
     */
    fun lands(editor: ConfigurationEditorPage) {
        val origin = editor.page.evaluate("() => location.origin").toString()
        val problems = mutableListOf<String>()
        for (key in LINKED) {
            val href =
                editor
                    .card(key)
                    .locator("a")
                    .first()
                    .getAttribute("href")
            editor.page.navigate("$origin$href")
            val deadline = System.currentTimeMillis() + 30_000
            var last: Map<String, Any?> = emptyMap()
            while (last["shown"] != true && System.currentTimeMillis() < deadline) {
                @Suppress("UNCHECKED_CAST")
                last = editor.page.evaluate(SHOWN, key) as Map<String, Any?>
                if (last["shown"] != true) Thread.sleep(250)
            }
            if (last["shown"] != true) problems += "$key: its link $href did not show the setting within 30s; final state: $last"
            if (key != LINKED.last()) {
                editor.open()
                editor.page.selectOption("#visibility", "all")
            }
        }
        problems.shouldBeEmpty()
    }

    /**
     * The installed manual prints one `- field: value` line for each public field below the heading of a setting. It writes
     * links for readers outside the application, so the prose is compared without link targets and code marks.
     */
    private const val DIFFERENCES =
        """async () => {
            const read = path => fetch(path, {cache: 'no-store'});
            const entries = (await (await read('${ConfigurationEditorPage.API}/catalog')).json()).data.descriptors;
            const manual = await (await read('/skill/core-configuration.md')).text();
            const linked = new DOMParser().parseFromString(await (await read('/docs/configuration')).text(), 'text/html');
            const docs = linked.body.textContent;
            const ids = [...linked.querySelectorAll('[id]')].map(node => node.id);
            const sections = new Map(manual.split('\n### ').slice(1).map(text => {
                const lines = text.split('\n');
                return [lines[0].replaceAll('`', ''), lines.filter(line => line.startsWith('- '))];
            }));
            // The public corpus has single-backtick spans. Keep their literal glob suffixes.
            const prose = value => String(value ?? '').replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
                .split('`').map((part, i) => i % 2 ? part : part.replaceAll('**', '')).join('').trim();
            const plain = v => Array.isArray(v) ? '[' + v.map(plain).join(', ') + ']' : v !== null && typeof v === 'object' ?
                '{' + Object.entries(v).map(([name, item]) => name + ': ' + plain(item)).join(', ') + '}' : String(v);
            const manualDefault = d => d.kind === 'literal' ? (d.value === '' ? '(empty)' : plain(d.value)) :
                d.kind === 'derived' ? d.rule : d.kind === 'absent' ? '(none)' : d.kind === 'required' ? '(required)' :
                Object.entries(d.profiles).map(([name, choice]) => manualDefault(choice) + ' (' + name + ')').join('; ');
            const formValue = v => v === '' ? 'Empty text' : typeof v === 'string' ? '"' + v + '"' :
                typeof v === 'object' ? JSON.stringify(v) : String(v);
            const formDefault = d => d.kind === 'literal' ? formValue(d.value) : d.kind === 'derived' ? 'Derived. ' + prose(d.rule) :
                d.kind === 'absent' ? 'Absent' : d.kind === 'required' ? 'Required, no default' :
                'By profile. ' + Object.entries(d.profiles).map(([name, choice]) => name + ': ' + formDefault(choice)).join('; ');
            const cards = [...document.querySelectorAll('#entries tr')];
            const problems = [];
            const expect = (ok, d, what) => { if (!ok) problems.push(d.key + ': ' + what); };
            if (cards.length !== entries.length) problems.push('The page has ' + cards.length + ' of ' + entries.length);
            if (sections.size !== entries.length) problems.push('The manual has ' + sections.size + ' of ' + entries.length);
            for (const d of entries) {
                cards.find(node => node.dataset.key === d.key)?.querySelector('a').click();
                const card = document.querySelector('#detail article[data-key="' + d.key + '"]');
                const section = sections.get(d.key);
                if (!card || !section) { problems.push(d.key + ': card ' + !!card + ', manual ' + !!section); continue; }
                const fact = id => card.querySelector('[data-fact=' + id + ']')?.textContent;
                const line = id => prose((section.find(text => text.startsWith('- ' + id + ':')) || '').slice(id.length + 3));
                for (const id of ['category', 'label', 'description', 'example_help', 'unit', 'risk', 'instructions']) {
                    expect(line(id) === prose(d[id] || ''), d, 'manual ' + id + ': ' + line(id));
                }
                for (const id of ['type', 'scope', 'owner', 'change_via', 'apply_mode', 'help_anchor']) {
                    expect(line(id) === d[id], d, 'manual ' + id + ': ' + line(id));
                }
                const members = text => text.replace(/^{|}$/g, '').split(', ').sort().join();
                const same = (id, value, text) => typeof value === 'number' ? Number(line(id)) === value :
                    value !== null && typeof value === 'object' ? members(line(id)) === members(prose(text)) : line(id) === prose(text);
                expect(same('default', d.default.value, manualDefault(d.default)), d, 'manual default: ' + line('default'));
                expect(same('example', d.example, d.example === '' ? '""' : plain(d.example)), d, 'manual example: ' + line('example'));
                expect(line('constraints') === prose(plain(d.constraints)), d, 'manual constraints: ' + line('constraints'));
                expect(line('aliases') === d.aliases.join(' or '), d, 'manual aliases: ' + line('aliases'));
                expect(card.querySelector('h3').textContent === d.label, d, 'label');
                for (const text of [prose(d.description), 'Example: ' + formValue(d.example) + '. ' + prose(d.example_help)]) {
                    expect(card.textContent.includes(text), d, 'the page lacks ' + text);
                }
                for (const id of ['category', 'unit', 'instructions', 'risk']) expect((fact(id) || '') === prose(d[id] || ''), d, id);
                for (const id of ['type', 'scope', 'owner', 'change_via', 'apply_mode']) {
                    expect(fact(id) === d[id].replaceAll('_', ' '), d, id);
                }
                expect(fact('default') === formDefault(d.default), d, 'default ' + fact('default'));
                const limits = Object.values(d.constraints).flat().map(String);
                expect(limits.every(limit => fact('constraints')?.includes(limit)), d, 'constraints');
                expect((fact('aliases') || '') === d.aliases.join(', '), d, 'aliases');
                const link = card.querySelector('a').getAttribute('href');
                expect(link === '/docs/configuration#' + encodeURIComponent(d.help_anchor), d, 'link ' + link);
                expect(docs.includes(d.key), d, 'the linked page lacks it');
                const hits = ids.filter(id => id === d.help_anchor).length;
                expect(hits === 1, d, 'the linked page has ' + hits + ' elements for its link');
            }
            cards.find(row => row.dataset.key === '${ConfigurationEditorPage.ACTIVITY}').querySelector('a').click();
            return problems.slice(0, 20);
        }"""

    /**
     * Where the browser left the element that the `key` argument names: its line boxes, whether the fragment targets it,
     * and what sits at the centre of each line box. A key can wrap onto a second line, and the centre of the union of its
     * two line boxes lies between them, so each line box is asked on its own.
     */
    private const val SHOWN =
        """key => {
            const el = document.getElementById(key);
            const state = {key: key, found: !!el, scrollY: Math.round(scrollY), innerHeight: innerHeight, href: location.href};
            if (!el) return state;
            const boxes = [...el.getClientRects()];
            const centres = boxes.map(box => document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2));
            const describe = node => node ?
                node.tagName.toLowerCase() + (node.id ? '#' + node.id : '') + ': ' + node.textContent.slice(0, 60) : null;
            let scroller = el.parentElement, scrolledBy = null;
            while (scroller) {
                if (scroller.scrollTop > 0) { scrolledBy = scroller.id + ' scrollTop=' + Math.round(scroller.scrollTop); break; }
                scroller = scroller.parentElement;
            }
            const target = document.querySelector(':target');
            return {
                ...state, found: true, text: el.textContent, top: Math.round(boxes[0].top), boxes: boxes.length,
                scrolledBy: scrolledBy, isTarget: target === el, atCentres: centres.map(node => node === el),
                centres: centres.map(describe),
                shown: el.textContent === key && target === el && centres.length > 0 && centres.every(node => node === el)
            };
        }"""

    /** One setting of the last generated table, whose link carries its key as it is, and one whose link encodes `[]`. */
    private val LINKED =
        listOf(
            "datapipelines.configuration.retention-seconds",
            "datapipelines.auth.oidc.providers[].name",
        )
}
