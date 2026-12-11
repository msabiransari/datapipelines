package co.datapipelines.locale

// What the presentation refuses, besides a programming error (PresentationCallError). The surface that called
// answers each with its own code, and adds the field's path: the library does not know it. No message carries a
// row's value.

/** A field's descriptor, or the shape it sits in, asks for a display the library does not admit. */
class InvalidPresentationField(
    message: String,
) : RuntimeException(message)

/** A valid field shows a local amount, and the deployment configures no currency. */
class LocalCurrencyUnconfigured : RuntimeException("A local amount needs the deployment setting datapipelines.org.currency.code")

/** A row's value is not one of its field, or a non-null amount has no usable currency code beside it. */
class PresentationValueMismatch(
    message: String,
) : RuntimeException(message)

/** A number needs more than [MAX_NUMERIC_DIGITS] digits. */
class PresentationLimitExceeded : RuntimeException("A number needs more than $MAX_NUMERIC_DIGITS digits")
