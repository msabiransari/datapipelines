package co.datapipelines.lake.parquet

import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.LakeTestDuckDb
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID

/** TEMPORARY (duckdb/duckdb-httpfs#560, #1271). Detect when the pinned driver can write with literal S3 names. */
class CopyDirectoryLiteralModeTripwireTest {
    @Test
    fun `directory COPY to a fresh S3 prefix fails with only the literal-mode secret`() {
        val storage = LakeMinio.storage(bucket = BUCKET)
        val prefix = "copy-${UUID.randomUUID()}"
        LakeTestDuckDb.open().use { database ->
            database.connection.createStatement().use { statement ->
                statement.execute("INSTALL httpfs")
                statement.execute("LOAD httpfs")
                val options =
                    "TYPE s3, KEY_ID '${storage.accessKey}', SECRET '${storage.secretKey}', REGION '${storage.region}', " +
                        "ENDPOINT '${storage.endpoint.removePrefix("http://")}', URL_STYLE 'path', USE_SSL false"
                statement.execute("CREATE SECRET dp_lake ($options)")
                statement.execute("SET s3_url_compatibility_mode = true")
                withClue(MESSAGE) {
                    val failure =
                        shouldThrow<SQLException> {
                            statement.execute(
                                "COPY (SELECT 1 AS k) TO 's3://$BUCKET/$prefix' (FORMAT parquet, FILE_SIZE_BYTES '1MB')",
                            )
                        }
                    failure.message.orEmpty() shouldContain "is not empty"
                }
            }
        }
        LakeMinio.client().use { client ->
            client.listObjectsV2 { it.bucket(BUCKET).prefix(prefix) }.contents().shouldBeEmpty()
        }
    }

    private companion object {
        const val BUCKET = "dp-copy-directory-tripwire"
        const val MESSAGE =
            "duckdb/duckdb-httpfs#560 looks fixed on the pinned driver. Remove the temporary outputs secret (#1271). " +
                "The append writer's database then sets literal-name mode (#1265)."
    }
}
