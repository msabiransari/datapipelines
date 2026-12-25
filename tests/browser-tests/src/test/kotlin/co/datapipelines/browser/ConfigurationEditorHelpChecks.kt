package co.datapipelines.browser

import io.kotest.matchers.collections.shouldBeEmpty

/** Compares every entry of the page with the installed definition and with the installed public manual, by exact ID. */
internal object ConfigurationEditorHelpChecks {
    fun agree(editor: ConfigurationEditorPage) {
        editor.page.selectOption("#visibility", "all")
        (editor.page.evaluate(DIFFERENCES) as List<*>).shouldBeEmpty()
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
            const docs = new DOMParser().parseFromString(await (await read('/docs/configuration')).text(), 'text/html').body.textContent;
            const sections = new Map(manual.split('\n### ').slice(1).map(text => {
                const lines = text.split('\n');
                return [lines[0].replaceAll('`', ''), lines.filter(line => line.startsWith('- '))];
            }));
            const prose = text => text.replace(/\]\([^)]*\)/g, ']').replaceAll('`', '').trim();
            const plain = v => Array.isArray(v) ? '[' + v.map(plain).join(', ') + ']' : v !== null && typeof v === 'object' ?
                '{' + Object.entries(v).map(([name, item]) => name + ': ' + plain(item)).join(', ') + '}' : String(v);
            const manualDefault = d => d.kind === 'literal' ? (d.value === '' ? '(empty)' : plain(d.value)) :
                d.kind === 'derived' ? d.rule : d.kind === 'absent' ? '(none)' : d.kind === 'required' ? '(required)' :
                Object.entries(d.profiles).map(([name, choice]) => manualDefault(choice) + ' (' + name + ')').join('; ');
            const formValue = v => v === '' ? 'Empty text' : typeof v === 'string' ? '"' + v + '"' :
                typeof v === 'object' ? JSON.stringify(v) : String(v);
            const formDefault = d => d.kind === 'literal' ? formValue(d.value) : d.kind === 'derived' ? 'Derived. ' + d.rule :
                d.kind === 'absent' ? 'Absent' : d.kind === 'required' ? 'Required, no default' :
                'By profile. ' + Object.entries(d.profiles).map(([name, choice]) => name + ': ' + formDefault(choice)).join('; ');
            const cards = [...document.querySelectorAll('#settings article')];
            const problems = [];
            const expect = (ok, d, what) => { if (!ok) problems.push(d.key + ': ' + what); };
            if (cards.length !== entries.length) problems.push('The page has ' + cards.length + ' of ' + entries.length);
            if (sections.size !== entries.length) problems.push('The manual has ' + sections.size + ' of ' + entries.length);
            for (const d of entries) {
                const card = cards.find(node => node.dataset.key === d.key);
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
                for (const text of [d.description, 'Example: ' + formValue(d.example) + '. ' + d.example_help]) {
                    expect(card.textContent.includes(text), d, 'the page lacks ' + text);
                }
                for (const id of ['category', 'unit', 'instructions', 'risk']) expect((fact(id) || '') === (d[id] || ''), d, id);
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
            }
            return problems.slice(0, 20);
        }"""
}
