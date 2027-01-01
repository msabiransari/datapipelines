package co.datapipelines.auth.oauth

/**
 * The two OAuth stores of one deployment (#1239, V81 and Business V7). They share the shape of their families, receipts
 * and issuer keys but never a row: every statement names the schema of its side.
 */
enum class OauthSide(
    internal val schema: String,
    internal val subjectColumn: String,
    val jwtType: String,
    val kidPrefix: String,
    /** The write-fence namespace of this side's facts. */
    val namespace: String,
) {
    SYSTEM("public", "subject_user_id", "dp-system+jwt", "system-", "system"),
    BUSINESS("business_auth", "subject_principal_id", "dp-business+jwt", "business-", "business"),
    ;

    /** The schema-qualified name of a table both sides have. */
    internal fun table(name: String): String = "$schema.$name"
}
