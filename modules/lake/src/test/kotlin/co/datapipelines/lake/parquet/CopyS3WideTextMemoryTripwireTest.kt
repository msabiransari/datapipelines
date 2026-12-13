package co.datapipelines.lake.parquet

import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.LakeTestDuckDb
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.sql.SQLException
import java.sql.Statement
import java.util.UUID

/**
 * KNOWN LIMIT (#1304). On the pinned driver a Parquet `COPY` to S3 of unique wide text that compresses very well runs
 * out of memory under a limit the same `COPY` to a local file passes: the memory the S3 write uses grows with the
 * uncompressed size of that text. The append writer has 512 MiB; this test shows the same at 128 MiB and one thread.
 * It turns red when the pinned driver writes the text to S3 within the limit, which ends the known limit.
 */
class CopyS3WideTextMemoryTripwireTest {
    @Test
    fun `wide compressible text fits the limit to a local file and runs out of memory to S3`() {
        val storage = LakeMinio.storage(bucket = BUCKET)
        val prefix = "wide-${UUID.randomUUID()}"
        val smallKey = "$prefix/small.parquet"
        LakeTestDuckDb.open().use { database ->
            database.connection.createStatement().use { statement ->
                statement.execute("INSTALL httpfs")
                statement.execute("LOAD httpfs")
                val options =
                    "TYPE s3, KEY_ID '${storage.accessKey}', SECRET '${storage.secretKey}', REGION '${storage.region}', " +
                        "ENDPOINT '${storage.endpoint.removePrefix("http://")}', URL_STYLE 'path', USE_SSL false"
                statement.execute("CREATE SECRET dp_lake ($options)")
                statement.execute("SET memory_limit = '128MiB'")
                statement.execute("SET threads = 1")

                statement.execute(copy(SMALL_ROWS, "s3://$BUCKET/$smallKey"))
                keys(prefix) shouldContainExactly listOf(smallKey)

                val local = database.directory.resolve("wide.parquet")
                statement.execute(copy(WIDE_ROWS, local.toString()))
                withClue("the local write of the same rows under the same limit") { Files.size(local) shouldBeGreaterThan 0L }

                writeToS3RunsOutOfMemory(statement, "s3://$BUCKET/$prefix/wide.parquet")
            }
        }
        withClue("a failed write leaves no object; the small object stays") { keys(prefix) shouldContainExactly listOf(smallKey) }
    }

    private fun writeToS3RunsOutOfMemory(
        statement: Statement,
        target: String,
    ) {
        withClue(MESSAGE) {
            val failure = shouldThrow<SQLException> { statement.execute(copy(WIDE_ROWS, target)) }
            failure.message.orEmpty() shouldContain "Out of Memory Error"
        }
    }

    private fun keys(prefix: String): List<String> =
        LakeMinio.client().use { client ->
            client
                .listObjectsV2 { it.bucket(BUCKET).prefix("$prefix/") }
                .contents()
                .map { it.key() }
                .sorted()
        }

    private companion object {
        const val BUCKET = "dp-copy-s3-wide-text-tripwire"
        const val SMALL_ROWS = 30_000
        const val WIDE_ROWS = 200_000
        const val MESSAGE =
            "The pinned DuckDB writes this text to S3 within the memory the local write needs, so the wide-text limit " +
                "of the append writer (#1304) looks fixed. Remove the \"Very compressible wide text\" paragraph of " +
                "docs/lake.md §7 and this test, rerun the capacity case a7_wide, and close #1304."

        fun copy(
            rows: Int,
            target: String,
        ): String =
            "COPY (SELECT i AS k, repeat(hash(i)::VARCHAR, 100) AS s FROM range($rows) t(i)) " +
                "TO '${target.replace("'", "''")}' (FORMAT parquet, COMPRESSION zstd, ROW_GROUP_SIZE 2048)"
    }
}
