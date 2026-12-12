package co.datapipelines.locale

/**
 * A caller of this library broke its contract: a locale without a pack, an unknown message key, the wrong
 * arguments or count for a message, or a value in a form the wire never carries. It is a programming error, never
 * a visitor's input error, so it carries no error code: a surface logs it privately and answers with its generic
 * 500.
 *
 * The message names keys, argument names and locale tags. It never carries an argument's value.
 */
class PresentationCallError(
    message: String,
) : RuntimeException(message)
