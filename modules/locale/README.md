# locale

The shipped message packs of the deployment's presentation locale, English (US) and Arabic (UAE), and the typed
display of values in it. Pure JVM library, no Spring, no markup. Its specification is `docs/module-structure.md`
§5.25; what each type looks like is `docs/type-system.md` §13.

**Public API** (`co.datapipelines.locale`)

```kotlin
val site = SitePresentations.create(
    PresentationSettings(Locale.forLanguageTag("ar-AE"), ZoneId.of("Asia/Dubai"), Currency.getInstance("AED")),
)
site.direction // "rtl"

val price = DisplayField(LogicalType.DECIMAL, nullable = true, precision = 12, scale = 2, display = MoneyDescriptor.Local)
site.validateField(price, shape)                                         // once, before the first row
site.format(price, CanonicalValue.ofWire(JsonEncoder.encode(v, column))) // each value

val key = MessageCatalogs.forLocale(site.settings.locale).key("value.true") // once, at startup
site.message(key)
```

Every text is plain: escape it once, where you print it.

A programming error raises `PresentationCallError`. A field, a deployment or a row that cannot be displayed raises
`InvalidPresentationField`, `LocalCurrencyUnconfigured`, `PresentationValueMismatch` or `PresentationLimitExceeded`.

**Dependencies:** `typesystem`, nothing else.

**Adding a message.** Add one entry to `manifest.json` and the text to *both* packs, all under
`src/main/resources/co/datapipelines/locale/messages/`:

- `kind` is `plain` (one string) or `plural` (one string per category: `one`, `other` in English; `zero`, `one`,
  `two`, `few`, `many`, `other` in Arabic). `family` names the consumer that owns the message.
- `arguments` are the `{name}` placeholders a caller fills. Every text uses all of them and no other. `{count}` is
  filled by a plural message itself: never declare it, and leave it out of a branch whose grammar says the number.
- Ship a key only with the consumer that prints it. The packs hold no plural message yet; the tests use their own.

**Testing it**

- `:modules:locale:check` runs everything, under an `ar-EG` default locale and a UTC+14 default time zone.
- `:modules:locale:validateLocalePacks` checks the packs alone; `jar` runs it first and packages nothing when it fails.
- `:modules:locale:packagedCatalogTest` uses the built JAR, with this module's directories off the classpath.
  `PresentationGoldens` there is what every type displays. A red golden after a Java upgrade means that visitors
  will read something else: review the new text, never recompute the expectation.
