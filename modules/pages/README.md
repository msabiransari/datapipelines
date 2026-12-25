# pages

The DP Pages domain (#1347; module-structure.md §5.30). Spring-free; later phases supply the adapters behind its ports.

- `Pages.compiler()`: the one compiler behind validate, save, receive and release for page and shape designs.
- `SourceReader`, `LiveReadPolicy`, `PolicyPort`, `ProtectedSelectionPort`: the shared ports, with the stock
  `RefusingPolicyPort` and `RefusingProtectedSelectionPort`.
- `Pages.renderer()`, `Pages.sampleRenderer()`, `HtmxRuntimeProvider`: the live and isolated saved-sample renderers.
- `PageRouteReservations`: the packaged production route reservations and their overlap matcher.
- `PagesPresentation`, `PagesText`, `PagesErrorCodes`: presentation, English text and the §7 codes.

Dependencies: `components`, `styles`, `typesystem`, `locale`, `dependency-contract`, `pipeline-contract`.

Tests: `./gradlew :modules:pages:test :modules:pages:compilePagesApiConsumerKotlin`. The consumer source set compiles
against the built JAR alone, so a public signature that names a component, style or Locale type fails there.
