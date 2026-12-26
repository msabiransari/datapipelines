# styles

The DP Pages theme presets and their packaged stylesheets (#1347; module-structure.md §5.28).

- `ThemePreset`, `ThemeAccent`, `Theme` and `ThemeTokens`: the four bundled themes and the tokens each declares.
- `PagesStylesheets`: the four theme sheets and the status sheet under `/co/datapipelines/styles/pages/v1/`, their
  exact bytes and their CSP `sha256-` hash sources.

The sheets are inlined unmodified in the isolated sample document, so a byte change is a hash change; the sample
document's policy is built from `PagesStylesheets.hashSources`.
