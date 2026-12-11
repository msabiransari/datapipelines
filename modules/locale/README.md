# locale

The shipped message packs of the deployment's presentation locale: English (US) and Arabic (UAE). Pure JVM
library, no Spring, no markup. Its specification is `docs/module-structure.md` §5.25.

**Public API** (`co.datapipelines.locale`)

```kotlin
val catalog = MessageCatalogs.forLocale(Locale.forLanguageTag("ar-AE"))
catalog.direction.value                    // "rtl"
catalog.message(catalog.key("value.true")) // plain text: escape it once, where you print it
```

Every invalid call raises `PresentationCallError`.

**Dependencies:** `typesystem`, nothing else.

**Adding a message.** Add one entry to `manifest.json` and the text to *both* packs, all under
`src/main/resources/co/datapipelines/locale/messages/`:

- `kind` is `plain` (one string) or `plural` (one string per category: `one`, `other` in English; `zero`, `one`,
  `two`, `few`, `many`, `other` in Arabic). `family` names the consumer that owns the message.
- `arguments` are the `{name}` placeholders a caller fills. Every text uses all of them and no other. `{count}` is
  filled by a plural message itself: never declare it, and leave it out of a branch whose grammar says the number.
- Ship a key only with the consumer that prints it. The packs hold no plural message yet; the tests use their own.

**Testing it**

- `:modules:locale:check` runs everything, under an `ar-EG` default locale.
- `:modules:locale:validateLocalePacks` checks the packs alone; `jar` runs it first and packages nothing when it fails.
- `:modules:locale:packagedCatalogTest` loads the packs from the built JAR, with this module's directories off the
  classpath.
