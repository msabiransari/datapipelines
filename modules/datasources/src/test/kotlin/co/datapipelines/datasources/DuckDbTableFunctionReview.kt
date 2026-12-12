package co.datapipelines.datasources

import co.datapipelines.typesystem.jdbc.DuckDbAuthorSqlGate
import co.datapipelines.typesystem.jdbc.DuckDbAuthorSqlRefusal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties

/** A driver or extension upgrade needs an explicit review of every new author-visible table function. */
internal class DuckDbTableFunctionReview(
    private val scratch: Path,
    private val directory: Path,
) {
    fun verify() {
        val extensions = listOf("httpfs", "aws", "avro", "iceberg")
        val properties =
            Properties().apply {
                setProperty("autoload_known_extensions", "false")
                setProperty("autoinstall_known_extensions", "false")
                setProperty("extension_directory", directory.toString())
            }
        DriverManager.getConnection("jdbc:duckdb:", properties).use { connection ->
            val core = connection.catalog()
            connection.createStatement().use { statement -> extensions.forEach { statement.execute("LOAD $it") } }
            val bundled = connection.catalog()

            val explicitlyRefused = (DuckDbAuthorSqlGate.REFUSED_NAMES + DuckDbAuthorSqlGate.STANDING_REFUSED_FUNCTIONS).toSet()
            val guarded =
                bundled.tableNames.filterTo(mutableSetOf()) { name ->
                    runCatching { DuckDbAuthorSqlGate.check("SELECT * FROM \"$name\"()") }.exceptionOrNull() is DuckDbAuthorSqlRefusal
                }
            val unclassified = bundled.tableNames - (REVIEWED_ALLOWED + guarded)
            val stale = (REVIEWED_ALLOWED - bundled.tableNames) + (explicitlyRefused - bundled.allNames)
            val conflicting = REVIEWED_ALLOWED.intersect(guarded)
            withClue(
                "Review new functions before accepting a DuckDB upgrade. Unclassified=$unclassified stale=$stale overlap=$conflicting",
            ) {
                unclassified shouldBe emptySet()
                stale shouldBe emptySet()
                conflicting shouldBe emptySet()
            }
            core.allNames.size shouldBe 1_163
            bundled.allNames.size shouldBe 1_240
            (core.tableNames intersect REVIEWED_ALLOWED).size shouldBe 123
            (core.tableNames intersect guarded).size shouldBe 21
            REVIEWED_ALLOWED.size shouldBe 147
            guarded.size shouldBe 70
            assertPathReadersFollowEngineAccessPolicy(connection)
        }
    }

    private fun assertPathReadersFollowEngineAccessPolicy(connection: Connection) {
        val path = scratch.resolve("local-fixture")
        connection.createStatement().use { statement ->
            statement.execute("SET enable_external_access = false")
            statement.execute("SET lock_configuration = true")
        }
        PATH_READERS.forEach { name ->
            withClue("$name must encounter the same external access control as the existing readers") {
                shouldThrow<SQLException> {
                    connection.createStatement().use { it.executeQuery("SELECT * FROM $name('$path')").close() }
                }.message shouldContain "file system operations are disabled by configuration"
            }
        }
    }

    private data class Catalog(
        val allNames: Set<String>,
        val tableNames: Set<String>,
    )

    private fun Connection.catalog(): Catalog =
        createStatement().use { statement ->
            statement.executeQuery("SELECT DISTINCT function_name, function_type FROM duckdb_functions()").use { rows ->
                val functions = buildList { while (rows.next()) add(rows.getString(1) to rows.getString(2)) }
                Catalog(
                    allNames = functions.map { (name, _) -> name }.toSet(),
                    tableNames = functions.filter { (_, type) -> type in TABLE_TYPES }.map { (name, _) -> name }.toSet(),
                )
            }
        }

    private companion object {
        val TABLE_TYPES = setOf("table", "table_macro", "pragma")

        val PATH_READERS =
            listOf(
                "read_csv",
                "read_single_csv_file",
                "read_json",
                "read_single_json_file",
                "read_parquet",
                "read_single_parquet_file",
                "parquet_page_index",
                "read_avro",
                "read_single_avro_file",
                "avro_metadata",
                "iceberg_files",
                "iceberg_history",
                "iceberg_manifests",
                "iceberg_partition_specs",
                "iceberg_partitions",
                "iceberg_refs",
                "iceberg_schemas",
            )

        val REVIEWED_ALLOWED =
            setOf(
                "add_parquet_key",
                "arrow_scan",
                "arrow_scan_dumb",
                "avro_metadata",
                "checkpoint",
                "collations",
                "copy_database",
                "database_list",
                "database_size",
                "disable_checkpoint_on_shutdown",
                "disable_object_cache",
                "disable_optimizer",
                "disable_print_progress_bar",
                "disable_profile",
                "disable_profiling",
                "disable_progress_bar",
                "disable_verification",
                "disable_verify_parallelism",
                "duckdb_approx_database_count",
                "duckdb_available_metrics",
                "duckdb_columns",
                "duckdb_connection_count",
                "duckdb_constraints",
                "duckdb_coordinate_systems",
                "duckdb_databases",
                "duckdb_dependencies",
                "duckdb_dialects",
                "duckdb_extensions",
                "duckdb_external_file_cache",
                "duckdb_functions",
                "duckdb_indexes",
                "duckdb_keywords",
                "duckdb_log_contexts",
                "duckdb_logs",
                "duckdb_logs_parsed",
                "duckdb_memory",
                "duckdb_optimizers",
                "duckdb_prepared_statements",
                "duckdb_profiling_settings",
                "duckdb_schemas",
                "duckdb_secret_type_parameters",
                "duckdb_secret_types",
                "duckdb_secrets",
                "duckdb_sequences",
                "duckdb_settings",
                "duckdb_table_sample",
                "duckdb_tables",
                "duckdb_temporary_files",
                "duckdb_types",
                "duckdb_variables",
                "duckdb_views",
                "enable_checkpoint_on_shutdown",
                "enable_object_cache",
                "enable_optimizer",
                "enable_print_progress_bar",
                "enable_profile",
                "enable_profiling",
                "enable_progress_bar",
                "enable_verification",
                "extension_versions",
                "force_checkpoint",
                "functions",
                "generate_series",
                "glob",
                "histogram",
                "histogram_values",
                "iceberg_column_stats",
                "iceberg_files",
                "iceberg_history",
                "iceberg_load_table_response",
                "iceberg_manifests",
                "iceberg_metadata",
                "iceberg_partition_specs",
                "iceberg_partition_stats",
                "iceberg_partitions",
                "iceberg_refs",
                "iceberg_scan",
                "iceberg_schema_properties",
                "iceberg_schemas",
                "iceberg_snapshots",
                "iceberg_table_properties",
                "iceberg_to_ducklake",
                "icu_calendar_names",
                "json_each",
                "json_tree",
                "load_aws_credentials",
                "metadata_info",
                "parquet_bloom_probe",
                "parquet_file_metadata",
                "parquet_full_metadata",
                "parquet_kv_metadata",
                "parquet_metadata",
                "parquet_page_index",
                "parquet_scan",
                "parquet_schema",
                "pg_timezone_names",
                "platform",
                "pragma_collations",
                "pragma_database_size",
                "pragma_metadata_info",
                "pragma_platform",
                "pragma_show",
                "pragma_storage_info",
                "pragma_table_info",
                "pragma_user_agent",
                "pragma_version",
                "range",
                "read_avro",
                "read_blob",
                "read_csv",
                "read_csv_auto",
                "read_duckdb",
                "read_json",
                "read_json_auto",
                "read_json_objects",
                "read_json_objects_auto",
                "read_ndjson",
                "read_ndjson_auto",
                "read_ndjson_objects",
                "read_parquet",
                "read_single_avro_file",
                "read_single_csv_file",
                "read_single_json_file",
                "read_single_parquet_file",
                "read_text",
                "remove_iceberg_schema_properties",
                "remove_iceberg_table_properties",
                "repeat",
                "repeat_row",
                "seq_scan",
                "set_iceberg_schema_properties",
                "set_iceberg_table_properties",
                "show",
                "show_databases",
                "show_tables",
                "show_tables_expanded",
                "sniff_csv",
                "storage_info",
                "summary",
                "table_info",
                "test_all_types",
                "test_vector_types",
                "unnest",
                "user_agent",
                "verify_parallelism",
                "version",
                "which_secret",
            )
    }
}
