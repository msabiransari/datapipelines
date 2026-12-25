package co.datapipelines.browser

import io.kotest.matchers.collections.shouldBeEmpty

/** Compares every entry of the page with the installed definition and with the installed public manual, by exact ID. */
internal object ConfigurationEditorHelpChecks {
    fun agree(editor: ConfigurationEditorPage) {
        editor.page.selectOption("#visibility", "all")
        (editor.page.evaluate(DIFFERENCES) as List<*>).shouldBeEmpty()
    }

    /** The manual prints a setting in a table with an example item below it, or in a section of its own. */
    private const val DIFFERENCES =
        """async () => {
            const read = path => fetch(path, {cache: 'no-store'});
            const entries = (await (await read('${ConfigurationEditorPage.API}/catalog')).json()).data.descriptors;
            const manual = await (await read('/skill/core-configuration.md')).text();
            const html = await (await read('/docs/configuration')).text();
            const lines = manual.split('\n');
            const cell = text => text.replaceAll('|', '\\|');
            const plain = value => value === '' ? '(empty)' : String(value);
            const manualDefault = d => d.kind === 'literal' ? plain(d.value) : d.kind === 'derived' ? d.rule :
                d.kind === 'absent' ? '(none)' : d.kind === 'required' ? '(required)' : '';
            const formValue = v => v === '' ? 'Empty text' : typeof v === 'string' ? '"' + v + '"' : String(v);
            const formDefault = d => d.kind === 'literal' ? formValue(d.value) : d.kind === 'derived' ? 'Derived. ' + d.rule :
                d.kind === 'absent' ? 'Absent' : d.kind === 'required' ? 'Required, no default' :
                'By profile. ' + Object.entries(d.profiles).map(([name, choice]) => name + ': ' + formDefault(choice)).join('; ');
            const cards = [...document.querySelectorAll('#settings article')];
            const problems = [];
            const expect = (ok, d, what) => { if (!ok) problems.push(d.key + ': ' + what); };
            if (cards.length !== entries.length) problems.push('The page has ' + cards.length + ' of ' + entries.length);
            for (const d of entries) {
                const name = '`' + d.key + '`';
                const card = cards.find(node => node.dataset.key === d.key);
                if (!card) { problems.push(d.key + ': no card'); continue; }
                const fact = id => card.querySelector('[data-fact=' + id + ']')?.textContent;
                const item = lines.find(line => line.startsWith('- ' + name + ': for example ')) || '';
                const at = lines.indexOf('### ' + name);
                const row = at < 0 ? lines.find(line => line.startsWith('| ' + name + ' |')) || '' :
                    lines.slice(at, lines.indexOf(item)).join('\n');
                for (const text of [d.description, d.example_help]) {
                    expect(card.textContent.includes(text), d, 'the page lacks ' + text);
                }
                expect(row.includes(cell(d.description)), d, 'manual description');
                for (const text of [d.example_help, d.unit, d.risk, d.instructions]) {
                    expect(!text || item.includes(text), d, 'the manual lacks ' + text);
                }
                expect(card.querySelector('h3').textContent === d.label, d, 'label');
                for (const field of ['category', 'unit', 'instructions', 'risk']) {
                    expect((fact(field) || '') === (d[field] || ''), d, field);
                }
                expect(fact('type') === d.type.replaceAll('_', ' '), d, 'type');
                expect(fact('apply_mode') === d.apply_mode.replaceAll('_', ' '), d, 'timing');
                expect(fact('default') === formDefault(d.default), d, 'default');
                const limits = Object.values(d.constraints).flat().map(String);
                expect(limits.every(limit => fact('constraints')?.includes(limit)), d, 'constraints');
                expect(d.aliases.every(alias => fact('aliases')?.includes(alias)), d, 'aliases');
                const link = card.querySelector('a').getAttribute('href');
                expect(link === '/docs/configuration#' + encodeURIComponent(d.help_anchor), d, 'link ' + link);
                expect(html.includes(d.key), d, 'the linked page lacks the setting');
                if (at < 0) continue;
                const field = id => lines.slice(at).find(line => line.startsWith('| ' + id + ' | ')) || '';
                expect(field('label').includes(d.label), d, 'manual label');
                expect(field('default').includes(cell(manualDefault(d.default))), d, 'manual default');
                expect(field('apply_mode').includes(d.apply_mode), d, 'manual timing');
                expect(limits.every(limit => field('constraints').includes(limit)), d, 'manual constraints');
            }
            return problems.slice(0, 20);
        }"""
}
