package co.datapipelines.lake.parquet

import co.datapipelines.lake.LakeCatalogs
import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.LakeProperties
import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.LakeTestDuckDb
import co.datapipelines.lake.LeaseKind
import co.datapipelines.lake.profiles.LakeProfile
import co.datapipelines.lake.profiles.LakeProfileFixtures
import org.apache.iceberg.DataFile
import org.apache.iceberg.FileFormat
import org.apache.iceberg.Metrics
import org.apache.iceberg.MetricsConfig
import org.apache.iceberg.PartitionSpec
import org.apache.iceberg.Schema
import org.apache.iceberg.SortOrder
import org.apache.iceberg.Table
import org.apache.iceberg.data.GenericFileWriterFactory
import org.apache.iceberg.data.GenericRecord
import org.apache.iceberg.data.Record
import org.apache.iceberg.io.OutputFileFactory
import org.apache.iceberg.types.Type
import org.apache.parquet.format.FileMetaData
import org.apache.parquet.format.Util
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.sql.Connection
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * #1264 A.3's fixture: real catalog tables on the module's MinIO, a DuckDB 2.0.1.0 writer set up as the compaction
 * scratch is (UTC, four threads, `preserve_insertion_order = true`, httpfs with the bucket's secret), the production
 * [DuckDbParquetCopy] + [ReturnedParquetMetrics], and Iceberg's own Java writer ([GenericFileWriterFactory]) as the
 * oracle of every metric. Footers are read from the bytes written, independently of either writer.
 *
 * Named without the `Test` suffix so `verifyTestsExecuted` counts only real test classes.
 */
internal class ReturnedParquetHarness : AutoCloseable {
    val storage = LakeMinio.storage(BUCKET)
    private val catalogs = LakeCatalogs(LakeProperties(enabled = true, storage = storage), LakeTestDb.catalogDatabase())
    private val database = LakeTestDuckDb.open(::initialize)
    val connection: Connection get() = database.connection
    private val fileCounter = AtomicLong()

    /** One DuckDB `COPY` written and converted: its raw `RETURN_STATS` row and the Iceberg data file built from it. */
    data class Written(
        val returned: ReturnedCopyFile,
        val file: DataFile,
    )

    /** A fresh table `rpm.t<random>` of [schema] with [properties] (metrics modes) set after creation. */
    fun table(
        schema: Schema,
        properties: Map<String, String> = emptyMap(),
        sortOrder: SortOrder = SortOrder.unsorted(),
    ): Table {
        val ns = LakeTestDb.lease(LeaseKind.NAMESPACE, NAMESPACE)
        try {
            catalogs.open(ns).use { it.createNamespace(NAMESPACE) }
        } finally {
            LakeTestDb.leases.release(ns.operationId)
        }
        val name = "t" + UUID.randomUUID().toString().replace("-", "")
        val lease = LakeTestDb.lease(LeaseKind.TABLE, "$NAMESPACE.$name")
        try {
            return catalogs.open(lease).use { session ->
                session.createTable(NAMESPACE, name, UUID.randomUUID(), schema, PartitionSpec.unpartitioned(), sortOrder, 1L)
                if (properties.isNotEmpty()) {
                    session.write { catalog ->
                        val table =
                            catalog.loadTable(
                                org.apache.iceberg.catalog.TableIdentifier
                                    .of(NAMESPACE, name),
                            )
                        val update = table.updateProperties()
                        properties.forEach { (key, value) -> update.set(key, value) }
                        update.commit()
                    }
                }
                session.loadTable(NAMESPACE, name)
            }
        } finally {
            LakeTestDb.leases.release(lease.operationId)
        }
    }

    /** The production statement over [querySql] into [table]'s `data/` with [profile]; executed, decoded, converted. */
    fun copy(
        table: Table,
        querySql: String,
        profile: LakeProfile = PROFILE,
        operationId: UUID = UUID.randomUUID(),
        taskId: Long = 0L,
    ): List<Written> {
        val copy = DuckDbParquetCopy.of(querySql, table.schema(), table.location(), profile, operationId, taskId)
        val returned = connection.createStatement().use { s -> s.executeQuery(copy.sql).use(copy::returnedFiles) }
        val target =
            ReturnedFileTarget(
                schema = table.schema(),
                metricsConfig = MetricsConfig.forTable(table),
                spec = table.spec(),
                partition = null,
                stamp = table.sortOrder(),
                directory = copy.directory,
            )
        return returned.map { Written(it, ReturnedParquetMetrics.dataFile(it, target)) }
    }

    /** Iceberg's Java writer over [rows] into one file of [table]: the oracle's metrics. */
    fun java(
        table: Table,
        rows: List<Record>,
    ): DataFile {
        val factory =
            GenericFileWriterFactory
                .Builder(table)
                .dataFileFormat(FileFormat.PARQUET)
                .dataSchema(table.schema())
                .dataSortOrder(table.sortOrder())
                .build()
        val output =
            OutputFileFactory
                .builderFor(table, 1, fileCounter.incrementAndGet())
                .operationId("oracle")
                .format(FileFormat.PARQUET)
                .build()
        val writer = factory.newDataWriter(output.newOutputFile(), table.spec(), null)
        writer.use { w -> rows.forEach(w::write) }
        return writer.toDataFile()
    }

    /** [querySql]'s rows as Iceberg records of [schema], read by column name (the same rows both writers get). */
    fun records(
        schema: Schema,
        querySql: String,
    ): List<Record> =
        connection.createStatement().use { s ->
            s.executeQuery(querySql).use { r ->
                buildList {
                    while (r.next()) {
                        val record = GenericRecord.create(schema)
                        schema.columns().forEachIndexed { i, field ->
                            val n = r.findColumn(field.name())
                            record.set(i, if (r.getObject(n) == null) null else value(r, n, field.type()))
                        }
                        add(record)
                    }
                }
            }
        }

    private fun value(
        r: java.sql.ResultSet,
        n: Int,
        type: Type,
    ): Any =
        when (type.typeId()) {
            Type.TypeID.BOOLEAN -> r.getBoolean(n)
            Type.TypeID.INTEGER -> r.getInt(n)
            Type.TypeID.LONG -> r.getLong(n)
            Type.TypeID.FLOAT -> r.getFloat(n)
            Type.TypeID.DOUBLE -> r.getDouble(n)
            Type.TypeID.DECIMAL -> r.getBigDecimal(n)
            Type.TypeID.STRING -> r.getString(n)
            Type.TypeID.BINARY -> ByteBuffer.wrap(r.getBytes(n))
            Type.TypeID.DATE -> r.getObject(n, LocalDate::class.java)
            Type.TypeID.TIME -> r.getObject(n, LocalTime::class.java)
            Type.TypeID.TIMESTAMP -> r.getObject(n, OffsetDateTime::class.java).withOffsetSameInstant(ZoneOffset.UTC)
            else -> error("no fixture value for $type")
        }

    /** The Parquet footer of [location], decoded from the object's bytes. */
    fun footer(
        table: Table,
        location: String,
    ): FileMetaData {
        val bytes =
            table
                .io()
                .newInputFile(location)
                .newStream()
                .use { it.readBytes() }
        val length = ByteBuffer.wrap(bytes, bytes.size - TRAILER, Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).int
        return Util.readFileMetaData(ByteArrayInputStream(bytes, bytes.size - TRAILER - length, length))
    }

    /** Every object key (and its bytes) under [prefix] of the bucket: the occupied-prefix check's before and after. */
    fun objects(prefix: String): Map<String, ByteArray> =
        LakeMinio.client().use { client ->
            client
                .listObjectsV2 { it.bucket(BUCKET).prefix(prefix.removePrefix("s3://$BUCKET/")) }
                .contents()
                .associate { o -> o.key() to client.getObjectAsBytes { it.bucket(BUCKET).key(o.key()) }.asByteArray() }
        }

    override fun close() = database.close()

    private fun initialize(connection: Connection) {
        connection.createStatement().use { st ->
            st.execute("SET TimeZone = 'UTC'")
            st.execute("SET threads = 4")
            st.execute("SET preserve_insertion_order = true")
            st.execute("INSTALL httpfs")
            st.execute("LOAD httpfs")
            // Test-only credentials of this JVM's MinIO; production binds them through LakeStagingStorage.
            st.execute(
                "CREATE SECRET lake (TYPE s3, KEY_ID '${quote(storage.accessKey)}', SECRET '${quote(storage.secretKey)}', " +
                    "REGION '${quote(storage.region)}', ENDPOINT '${quote(storage.endpoint.removePrefix("http://"))}', " +
                    "URL_STYLE 'path', USE_SSL false)",
            )
        }
    }

    private fun quote(text: String?): String = requireNotNull(text).replace("'", "''")

    companion object {
        const val BUCKET = "dp-lake-returned1264"
        const val NAMESPACE = "rpm"
        private const val TRAILER = 8

        /** The built-in profile: a 1 MiB row group and the built-in file target. */
        val PROFILE: LakeProfile = LakeProfileFixtures.builtIn()

        /** The metrics an R3 parity check compares (column sizes differ by encoding and are not compared). */
        fun comparable(metrics: Metrics): List<Any?> =
            listOf(
                metrics.recordCount(),
                metrics.valueCounts().orEmpty(),
                metrics.nullValueCounts().orEmpty(),
                metrics.nanValueCounts().orEmpty(),
                metrics.lowerBounds().orEmpty(),
                metrics.upperBounds().orEmpty(),
            )

        fun metrics(file: DataFile): Metrics =
            Metrics(
                file.recordCount(),
                file.columnSizes(),
                file.valueCounts(),
                file.nullValueCounts(),
                file.nanValueCounts(),
                file.lowerBounds(),
                file.upperBounds(),
            )
    }
}
