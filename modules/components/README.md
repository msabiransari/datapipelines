# components

The DP Pages component catalog and renderer (#1347; module-structure.md §5.29).

- `ComponentTemplate`, `LayoutTemplate`, `PagesTemplates`: the closed catalog. Only a fixed identifier selects a
  template under `/co/datapipelines/components/pages/v1/`; no design names a path.
- `PagesTemplateEngine`: a classpath-only FreeMarker configuration with HTML auto-escaping, no API built-ins and no
  localized lookup.
- `PageDocumentRenderer`: documents, fragments and status documents within a byte ceiling, with `lang`, `dir` and
  every value taken from the isolated `SitePresentation` it is handed.
- `PassiveHtml`, `PngImages`, `BundledLogo`, `BoundedUtf8Writer`: the passive subset, the PNG check, the bundled logo
  and the bounded writer.

Dependencies: `typesystem`, `locale` (`api`), FreeMarker and jsoup.

Tests: `./gradlew :modules:components:test :modules:components:packagedComponentsTest`. The second suite runs against
the built JAR alone.
