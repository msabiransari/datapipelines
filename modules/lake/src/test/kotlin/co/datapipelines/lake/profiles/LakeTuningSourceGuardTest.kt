package co.datapipelines.lake.profiles

import co.datapipelines.lake.profiles.LakeTuningSourceGuard.LAKE
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * M8 (brief 956 C.2, P11): append and maintenance code get a tuning value (a byte size, a file count, a ratio, an
 * interval, a window) from a `LakeProfile` property and nowhere else. Five rules over the main sources, red when:
 * - (a) code under `append/`, `maintenance/` or `parquet/` holds a numeric literal other than 0 and 1 that the
 *   allowlist does not name (a constant's declaration is its literal; #1264 admits D7's exact 8 MiB ceiling alone);
 * - (b) that code refers to a numeric constant, whatever the case of its name (a `const val`, or a `val` set from a
 *   number, a `Duration` or a `DataSize`, at top level, in an `object` or in a companion object), declared anywhere
 *   else in the main sources, `profiles/` included, by `Owner.name`, `Class.Companion.name`, a fully qualified
 *   `package.name`, an import, or a bare name in the declaring package: moving a constant to a helper does not pass.
 *   A constructor parameter, an instance property (every `LakeProfile` property) and a local value are not constants;
 * - (c) that code reads an Iceberg table property (`properties()`, `PropertyUtil`, a `TableProperties` name) or a
 *   LakeProperties group the allowlist does not name; the writer hands the profile whole to the shared COPY writer (#1265)
 *   and reads none back;
 * - (d) anything in `modules/lake`, `modules/web` or `modules/app` main but the start-up seed, its wiring and the boot
 *   rule reads `LakeProperties.maintenance.window` or `.maxBytesRewrittenPerRun` (as a member or by its key);
 * - (e) code under `maintenance/` reads protection days or the orphan grace from anything but LakeProperties.
 *
 * What the scan cannot see, so M8 claims exactly these five rules: a value computed from an admitted constant or
 * from 0 and 1 (a `val` initialised by an expression that does not start with a number, a `Duration` or a `DataSize`,
 * a getter or a function returning a number); a number reached by reflection, a resource file or a string parsed at
 * run time; a constant reached through an import alias of its owner; a LakeProperties read through a receiver not
 * named `properties` or `lakeProperties`; a retention value read through a variable typed `Retention` that was
 * filled from elsewhere. `KotlinText.code` blanks comments and string or character literal contents (outside and
 * inside `${ ... }`) while scanning `${ ... }` template expressions — backtick-quoted identifiers included — as
 * Kotlin code (#1274), so a size or constant reference interpolated into a scoped string is red while the same
 * text in literal string content is not. `KotlinText.withoutComments` strips comments (including comments inside
 * `${ ... }`) while preserving string and character literals (outside and inside `${ ... }`) and `${ ... }` code,
 * which rules (c), (d), (e) and `missingAllowlistEntries` read for keys and allowlisted tokens.
 *
 * The fixtures each add or replace sources over the real tree and must turn red on their own rule and on no other.
 */
class LakeTuningSourceGuardTest {
    private val writerPath = "${LAKE}append/ParquetAppendWriter.kt"
    private val copyPath = "${LAKE}parquet/DuckDbParquetCopy.kt"
    private val writer: String = real.single { it.path == writerPath }.text

    @Test
    fun `the real tree passes, the real writer, seed and boot rule included`() {
        withClue("the scan read the scoped code") {
            real.count { it.path.startsWith("${LAKE}append/") } shouldBeGreaterThanOrEqual MIN_APPEND_FILES
        }
        LakeTuningSourceGuard.SEED_READERS.forEach { path -> withClue(path) { real.map { it.path } shouldContain path } }
        withClue("every violation, one per line:\n" + realViolations.joinToString("\n")) { realViolations.shouldBeEmpty() }
    }

    @Test
    fun `every allowlist entry names a file that holds its token, so no stale entry admits a later constant`() {
        LakeTuningSourceGuard.ALLOWLIST.forEach { entry ->
            val source = real.singleOrNull { it.path == LAKE + entry.file }
            withClue("${entry.file}: ${entry.token}") {
                (source != null) shouldBe true
                KotlinText.withoutComments(requireNotNull(source).text) shouldContain entry.token
                entry.reason.isNotBlank() shouldBe true
            }
        }
        LakeTuningSourceGuard.missingAllowlistEntries(real).shouldBeEmpty()
    }

    @Test
    fun `parquet code is scoped, and its one admitted size is D7's exact ceiling declaration`() {
        withClue("the scan read the shared writer") { real.count { it.path.startsWith("${LAKE}parquet/") } shouldBeGreaterThanOrEqual 2 }
        val copy = real.single { it.path == copyPath }.text
        withClue("the ceiling is declared exactly once") { copy.split(LakeTuningSourceGuard.ROW_GROUP_CEILING).size shouldBe 2 }
        LakeTuningSourceGuard.ALLOWLIST.filter { it.file.startsWith("parquet/") }.map { it.token } shouldBe
            listOf(LakeTuningSourceGuard.ROW_GROUP_CEILING)
        withClue("the retired row-loop cadence has no allowance") {
            LakeTuningSourceGuard.ALLOWLIST.none { it.token.contains("CHECK_EVERY_ROWS") } shouldBe true
        }
    }

    @Test
    fun `G6 - a second hard-coded size beside the ceiling or in another parquet helper is red on rule a`() {
        val beside =
            real
                .single { it.path == copyPath }
                .text
                .replaceOnce(
                    "        const val ROW_GROUP_CAP_BYTES = 8_388_608L\n",
                    "        const val ROW_GROUP_CAP_BYTES = 8_388_608L\n        const val FILE_CAP_BYTES = 134_217_728L\n",
                )
        redOnly('a', mapOf(copyPath to beside)).map { it.what }.single() shouldContain "134_217_728L"
        val helper = "package co.datapipelines.lake.parquet\n\nobject ParquetSizes {\n    const val ROW_GROUP_BYTES = 1_048_576L\n}\n"
        redOnly('a', mapOf("${LAKE}parquet/ParquetSizes.kt" to helper)).map { it.what }.single() shouldContain "1_048_576L"
        val copied = "package co.datapipelines.lake.parquet\n\nobject Other {\n    const val ROW_GROUP_CAP_BYTES = 8_388_608L\n}\n"
        withClue("the allowance is for its own file only") {
            redOnly('a', mapOf("${LAKE}parquet/Other.kt" to copied)).map { it.what }.single() shouldContain "8_388_608L"
        }
    }

    @Test
    fun `G7 - the ceiling changed alone is red on rule a and its exact allowance is no longer present`() {
        val changed =
            real
                .single { it.path == copyPath }
                .text
                .replaceOnce("ROW_GROUP_CAP_BYTES = 8_388_608L", "ROW_GROUP_CAP_BYTES = 16_777_216L")
        redOnly('a', mapOf(copyPath to changed)).map { it.what }.single() shouldContain "16_777_216L"
        val merged = real.filter { it.path != copyPath } + GuardSource(copyPath, changed)
        LakeTuningSourceGuard.missingAllowlistEntries(merged).map { it.token } shouldBe listOf(LakeTuningSourceGuard.ROW_GROUP_CEILING)
    }

    /**
     * The shared COPY writer's own inline shape (#1274): the quote-escaping call inside the string template is
     * scanned as code, so hoisting `val quoted` into the template changes nothing the rules can see.
     */
    @Test
    fun `the inline nested-template COPY shape adds no violation`() {
        val inline =
            real
                .single { it.path == copyPath }
                .text
                .replaceOnce(
                    "val quoted = directory.replace(\"'\", \"''\")\n            val sql =\n                " +
                        "\"COPY (\$querySql) TO '\$quoted' (FORMAT parquet,",
                    "val sql =\n                \"COPY (\$querySql) TO '\${directory.replace(\"'\", \"''\")}' (FORMAT parquet,",
                )
        val merged = real.filter { it.path != copyPath } + GuardSource(copyPath, inline)
        (LakeTuningSourceGuard.violations(merged) - realViolations.toSet()).shouldBeEmpty()
    }

    /**
     * A hard-coded size on the statement after the nested-template COPY string is red on rule (a) (#1274):
     * the template's closing brace does not swallow the code that follows it.
     */
    @Test
    fun `a hard-coded size beside the inline nested-template COPY string is red on rule a`() {
        val inline =
            real
                .single { it.path == copyPath }
                .text
                .replaceOnce(
                    "val quoted = directory.replace(\"'\", \"''\")\n            val sql =\n                " +
                        "\"COPY (\$querySql) TO '\$quoted' (FORMAT parquet,",
                    "val sql =\n                \"COPY (\$querySql) TO '\${directory.replace(\"'\", \"''\")}' (FORMAT parquet,",
                ).replaceOnce(
                    "            return DuckDbParquetCopy(sql, directory, stem, names, rowGroup)",
                    "            const val EXTRA_CAP_BYTES = 134_217_728L\n" +
                        "            return DuckDbParquetCopy(sql, directory, stem, names, rowGroup)",
                )
        redOnly('a', mapOf(copyPath to inline)).map { it.what }.single() shouldContain "134_217_728L"
    }

    /** A size interpolated into a scoped string is red on rule (a); the literal text around it is not. */
    @Test
    fun `a hard-coded size inside a string template is red on rule a, the literal text around it is not`() {
        val sizes =
            "package co.datapipelines.lake.parquet\n\nobject TemplateSizes {\n" +
                "    val sqlLine = \"size \${run { 1 } + 134_217_728L} SQL 99\"\n}\n"
        val what = redOnly('a', mapOf("${LAKE}parquet/TemplateSizes.kt" to sizes)).map { it.what }.single()
        what shouldContain "134_217_728L"
        what.contains("99") shouldBe false
    }

    /** Braces in a backtick-quoted identifier neither close an enclosing template early nor leave it unclosed (#1274). */
    @Test
    fun `a size after a brace in a backtick-quoted identifier inside a template is red on rule a`() {
        val closingBrace =
            "package co.datapipelines.lake.parquet\n\nobject TemplateBackticks {\n" +
                "    private fun `}`(): Long = 0L\n\n" +
                "    val sqlLine = \"size \${`}`() + 134_217_728L} SQL 99\"\n}\n"
        val what = redOnly('a', mapOf("${LAKE}parquet/TemplateBackticks.kt" to closingBrace)).map { it.what }.single()
        what shouldContain "134_217_728L"
        what.contains("99") shouldBe false
        val openingBrace =
            "package co.datapipelines.lake.parquet\n\nobject TemplateOpenBacktick {\n" +
                "    private fun `{`(): Long = 0L\n\n" +
                "    val sqlLine = \"size \${`{`()} SQL 99\"\n}\n"
        val merged = real + GuardSource("${LAKE}parquet/TemplateOpenBacktick.kt", openingBrace)
        (LakeTuningSourceGuard.violations(merged) - realViolations.toSet()).shouldBeEmpty()
    }

    /** The comment inside the template is stripped to one space separator in both modes, so the size stays red (#1274). */
    @Test
    fun `a size inside a commented template branch is red on rule a, the comment never surfacing`() {
        val flags =
            "package co.datapipelines.lake.parquet\n\nobject TemplateFlags {\n" +
                "    val sqlLine = \"size \${if (flag) 1 else/*units*/134_217_728L} SQL 99\"\n}\n"
        val what = redOnly('a', mapOf("${LAKE}parquet/TemplateFlags.kt" to flags)).map { it.what }.single()
        what shouldContain "134_217_728L"
        what.contains("units") shouldBe false
        what.contains("99") shouldBe false
        val code = KotlinText.code(flags)
        val uncommented = KotlinText.withoutComments(flags)
        code.contains("units") shouldBe false
        uncommented.contains("units") shouldBe false
        code shouldContain "else 134_217_728L"
        uncommented shouldContain "else 134_217_728L"
    }

    /**
     * The base writer's two size constants are red on rule (a). Since #1265 the writer sets no table property, so the
     * allowlist no longer admits the base's two `TableProperties` writes either: rule (c) names exactly those.
     */
    @Test
    fun `the base writer's two size constants are red on rule a`() {
        val base = resource("ParquetAppendWriter.base.txt")
        val merged = real.filter { it.path != writerPath } + GuardSource(writerPath, base)
        val found = LakeTuningSourceGuard.violations(merged) - realViolations.toSet()
        val sizes = found.filter { it.rule == 'a' }
        sizes.any { it.what.contains("ROW_GROUP_BYTES") } shouldBe true
        sizes.any { it.what.contains("FILE_BYTES = 64L") } shouldBe true
        found.filter { it.rule != 'a' }.map { it.rule to it.what } shouldBe
            listOf('c' to "TableProperties.PARQUET_COMPRESSION", 'c' to "TableProperties.PARQUET_ROW_GROUP_SIZE_BYTES")
    }

    @Test
    fun `a size constant in a helper outside append imported by the writer is red on rule b`() {
        val helper = "package co.datapipelines.lake.tuning\n\nobject WriterSizes {\n    const val FILE_BYTES = 64L * 1024 * 1024\n}\n"
        val edited =
            writer
                .replaceOnce(PROFILE_IMPORT, "$PROFILE_IMPORT\nimport co.datapipelines.lake.tuning.WriterSizes")
                .replaceOnce(PROFILE_READ, "WriterSizes.FILE_BYTES")
        val found = redOnly('b', mapOf(writerPath to edited, "${LAKE}tuning/WriterSizes.kt" to helper))
        found.map { it.what }.single() shouldContain "WriterSizes.FILE_BYTES"
    }

    /** The constant interpolated into a scoped string is as red as the bare reference beside it (#1274). */
    @Test
    fun `an external constant interpolated into a scoped string is red on rule b`() {
        val helper = "package co.datapipelines.lake.tuning\n\nobject WriterSizes {\n    const val FILE_BYTES = 64L * 1024 * 1024\n}\n"
        val edited =
            writer
                .replaceOnce(PROFILE_IMPORT, "$PROFILE_IMPORT\nimport co.datapipelines.lake.tuning.WriterSizes")
                .replaceOnce(PROFILE_READ, "\"target \${WriterSizes.FILE_BYTES} bytes\"")
        val found = redOnly('b', mapOf(writerPath to edited, "${LAKE}tuning/WriterSizes.kt" to helper))
        found.map { it.what }.single() shouldContain "WriterSizes.FILE_BYTES"
    }

    /** The same constant as plain string text is not a reference: code mode blanks it (#1274). */
    @Test
    fun `the same constant as plain string text is not a reference`() {
        val helper = "package co.datapipelines.lake.tuning\n\nobject WriterSizes {\n    const val FILE_BYTES = 64L * 1024 * 1024\n}\n"
        val edited =
            writer
                .replaceOnce(PROFILE_IMPORT, "$PROFILE_IMPORT\nimport co.datapipelines.lake.tuning.WriterSizes")
                .replaceOnce(PROFILE_READ, "\"WriterSizes.FILE_BYTES\"")
        val merged =
            real.filter { it.path != writerPath } +
                listOf(GuardSource(writerPath, edited), GuardSource("${LAKE}tuning/WriterSizes.kt", helper))
        (LakeTuningSourceGuard.violations(merged) - realViolations.toSet()).shouldBeEmpty()
    }

    @Test
    fun `the same constant in an object under profiles is red on rule b, while the profile's own property read passes`() {
        val helper =
            "package co.datapipelines.lake.profiles\n\nobject ProfileDefaults {\n    const val TARGET_FILE_BYTES = 64L * 1024 * 1024\n}\n"
        val edited =
            writer
                .replaceOnce(PROFILE_IMPORT, "$PROFILE_IMPORT\nimport co.datapipelines.lake.profiles.ProfileDefaults.TARGET_FILE_BYTES")
                .replaceOnce(PROFILE_READ, TARGET)
        withClue("the fixture still takes the LakeProfile it no longer reads") { edited shouldContain "profile: LakeProfile" }
        val found = redOnly('b', mapOf(writerPath to edited, "${LAKE}profiles/ProfileDefaults.kt" to helper))
        found.map { it.what }.single() shouldContain "ProfileDefaults.TARGET_FILE_BYTES"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("helperShapes")
    fun `a numeric constant of any name read from a helper is red on rule b`(
        shape: String,
        helper: Pair<String, String>,
        import: String,
        read: String,
        expected: String,
    ) {
        val replaced = writer.replaceOnce(PROFILE_READ, read)
        val edited = if (import.isEmpty()) replaced else replaced.replaceOnce(PROFILE_IMPORT, "$PROFILE_IMPORT\nimport $import")
        val found = redOnly('b', mapOf(writerPath to edited, LAKE + helper.first to helper.second))
        withClue(shape) { found.map { it.what }.single() shouldContain "$expected (declared in" }
    }

    @Test
    fun `a LakeProfile property with a default, an instance property and a local value add no violation`() {
        val profilePath = "${LAKE}profiles/LakeProfile.kt"
        val profile =
            real
                .single { it.path == profilePath }
                .text
                .replaceOnce("    val targetFileBytes: Long,", "    val targetFileBytes: Long = 67108864L,")
        val sizes =
            "package co.datapipelines.lake.profiles\n\nclass WriterSizes {\n    val fileBytes = 67108864L\n\n" +
                "    fun rowGroup(): Long {\n        val rowGroupBytes = 1048576L\n        return rowGroupBytes\n    }\n}\n"
        val edited =
            writer
                .replaceOnce(PROFILE_READ, "sizes.fileBytes + sizes.rowGroup() + profile.targetFileBytes")
        withClue("the fixture reads the LakeProfile property beside the instance and local values") {
            edited shouldContain "profile.targetFileBytes"
        }
        val merged =
            real.filter { it.path != profilePath && it.path != writerPath } +
                listOf(
                    GuardSource(profilePath, profile),
                    GuardSource(writerPath, edited),
                    GuardSource("${LAKE}profiles/WriterSizes.kt", sizes),
                )
        (LakeTuningSourceGuard.violations(merged) - realViolations.toSet()).shouldBeEmpty()
    }

    @Test
    fun `the target read back from a table property is red on rule c`() {
        val edited =
            writer
                .replaceOnce(PROFILE_IMPORT, "$PROFILE_IMPORT\nimport org.apache.iceberg.util.PropertyUtil")
                .replaceOnce(
                    PROFILE_READ,
                    "PropertyUtil.propertyAsLong(table.properties(), TableProperties.WRITE_TARGET_FILE_SIZE_BYTES, " +
                        "profile.targetFileBytes)",
                )
        val found = redOnly('c', mapOf(writerPath to edited))
        found.map { it.what } shouldContain "TableProperties.WRITE_TARGET_FILE_SIZE_BYTES"
    }

    @Test
    fun `a second reader of the seed's window in modules web is red on rule d`() {
        val reader =
            "package co.datapipelines.web.config\n\nimport co.datapipelines.lake.LakeProperties\n\n" +
                "class MaintenanceWindowBanner(\n    private val properties: LakeProperties,\n) {\n" +
                "    fun window(): String = properties.maintenance.window\n}\n"
        redOnly('d', mapOf("modules/web/src/main/kotlin/co/datapipelines/web/config/MaintenanceWindowBanner.kt" to reader))
    }

    @Test
    fun `the planner's four deployment keys read under maintenance add no violation`() {
        val reader =
            planReader(
                LakeTuningSourceGuard.ADMITTED_PLAN_KEYS.joinToString("\n") { "    val ${it.token} = properties.maintenance.${it.token}" },
            )
        val merged = real + GuardSource("${LAKE}maintenance/plan/PlanKeysReader.kt", reader)
        (LakeTuningSourceGuard.violations(merged) - realViolations.toSet()).shouldBeEmpty()
    }

    @Test
    fun `any other maintenance member read beside the plan keys stays red on rules c and d`() {
        val reader = planReader("    val page = properties.maintenance.planPageSize\n    val other = properties.maintenance.planWindow")
        val merged = real + GuardSource("${LAKE}maintenance/plan/PlanKeysReader.kt", reader)
        val added = LakeTuningSourceGuard.violations(merged) - realViolations.toSet()
        added.map { it.rule }.toSet() shouldBe setOf('c', 'd')
        added.forEach { withClue(it) { it.what.contains("planPageSize") shouldBe false } }
    }

    @Test
    fun `a retention value read from a profile under maintenance is red on rule e`() {
        val reader =
            "package co.datapipelines.lake.maintenance\n\nimport co.datapipelines.lake.profiles.LakeProfile\n\n" +
                "class RetentionFromProfile(\n    private val profile: LakeProfile,\n) {\n" +
                "    fun protection(): Int = profile.retention.protectionDays\n}\n"
        redOnly('e', mapOf("${LAKE}maintenance/RetentionFromProfile.kt" to reader))
    }

    @Test
    fun `the stripper blanks nested comments and strings but keeps the line count`() {
        val text = "val a = 1 /* x /* 7 */ 8 */ + 2\n// 9\nval s = \"10\" + \"\"\"11\n12\"\"\"\n"
        val code = KotlinText.code(text)
        code.lines().size shouldBe text.lines().size
        listOf("7", "8", "9", "10", "11", "12").forEach { withClue(it) { code.contains(it) shouldBe false } }
        code shouldContain "+ 2"
    }

    @Test
    fun `a line string's template is scanned as code and its literal text is blanked`() {
        val text = "val sql = \"COPY (\$q) TO '\${dir.replace(\"'\", \"''\")}' (COMPRESSION_LEVEL 3, ZSTD 99)\" + tail\n"
        val code = KotlinText.code(text)
        code shouldContain "dir.replace(\"\", \"\")"
        listOf("COMPRESSION", "ZSTD", "3", "99").forEach { withClue(it) { code.contains(it) shouldBe false } }
        code.lines().size shouldBe text.lines().size
        KotlinText.withoutComments(text) shouldBe text
    }

    @Test
    fun `a comment inside a template is stripped and the expression around it kept`() {
        val text = "val s = \"a\${dir/* 77 */.name}b\"\n"
        KotlinText.code(text) shouldBe "val s = \" dir .name \"\n"
        KotlinText.withoutComments(text) shouldBe "val s = \"a\${dir .name}b\"\n"
        val nested = "val s = \"a\${dir/* 77 */.replace(\"'\", \"''\")}b\"\n"
        KotlinText.code(nested) shouldBe "val s = \" dir .replace(\"\", \"\") \"\n"
        KotlinText.withoutComments(nested) shouldBe "val s = \"a\${dir .replace(\"'\", \"''\")}b\"\n"
    }

    @Test
    fun `an escaped dollar and an escaped quote are literal text, not a template or a close`() {
        val text = "val s = \"a \\\${b(\\\"9\\\")} 7\"\n"
        val code = KotlinText.code(text)
        code shouldBe "val s = \"\"\n"
        listOf("b(", "9", "7").forEach { withClue(it) { code.contains(it) shouldBe false } }
        KotlinText.withoutComments(text) shouldBe text
    }

    @Test
    fun `an unterminated literal before a newline keeps the line count and the next line's code`() {
        val text = "\"abc\\\nconst val NEXT_LINE = 134_217_728L\n"
        val code = KotlinText.code(text)
        code shouldBe "\"\"\nconst val NEXT_LINE = 134_217_728L\n"
        code.lines().size shouldBe text.lines().size
        val uncommented = KotlinText.withoutComments(text)
        uncommented shouldBe text
        uncommented.lines().size shouldBe text.lines().size
        val charText = "'a\\\nconst val NEXT_LINE = 134_217_728L\n"
        val charCode = KotlinText.code(charText)
        charCode shouldBe "''\nconst val NEXT_LINE = 134_217_728L\n"
        charCode.lines().size shouldBe charText.lines().size
        val charUncommented = KotlinText.withoutComments(charText)
        charUncommented shouldBe charText
        charUncommented.lines().size shouldBe charText.lines().size
        KotlinText.withoutComments("'a\\\nconst val NEXT_LINE = 134_217_728L /* c */\n") shouldBe
            "'a\\\nconst val NEXT_LINE = 134_217_728L  \n"
    }

    @Test
    fun `a raw string's templates are code, its text blanked, its newlines kept`() {
        val text = "val q = \"\"\"a \${fn(\"x\", \"\"\"y\"\"\")} b\n11\n22\"\"\"\n"
        val code = KotlinText.code(text)
        code shouldBe "val q = \" fn(\"\", \"\") \n\n\"\n"
        code.lines().size shouldBe text.lines().size
        listOf("11", "22").forEach { withClue(it) { code.contains(it) shouldBe false } }
        KotlinText.withoutComments(text) shouldBe text
    }

    @Test
    fun `a raw string closes on a four-quote run and a backslash does not escape its template`() {
        val text = "val q = \"\"\" \\\${stillTemplate(99)} 22\"\"\"\" + after\n"
        val code = KotlinText.code(text)
        code shouldBe "val q = \" stillTemplate(99) \" + after\n"
        code.lines().size shouldBe text.lines().size
        listOf("22", "\\").forEach { withClue(it) { code.contains(it) shouldBe false } }
        KotlinText.withoutComments(text) shouldBe text
    }

    @Test
    fun `a quote run shorter than three inside a raw string is content, not a close`() {
        val text = "val q = \"\"\"a \"x\" \"\"y\"\" b\"\"\" + after\n"
        val code = KotlinText.code(text)
        code shouldBe "val q = \"\" + after\n"
        code.lines().size shouldBe text.lines().size
        listOf("x", "y").forEach { withClue(it) { code.contains(it) shouldBe false } }
        KotlinText.withoutComments(text) shouldBe text
    }

    @Test
    fun `a backtick-quoted identifier in code or a template hides braces, quotes and comment markers`() {
        val text = "val s = \"size \${`}`(/* 77 */) + `{`() + `\"`() + `/*`()} SQL 99\"\n"
        val code = KotlinText.code(text)
        code shouldBe "val s = \" `}`( ) + `{`() + `\"`() + `/*`() \"\n"
        code.lines().size shouldBe text.lines().size
        code.contains("99") shouldBe false
        KotlinText.withoutComments(text) shouldBe "val s = \"size \${`}`( ) + `{`() + `\"`() + `/*`()} SQL 99\"\n"
        val unterminated = "`unterminated\nconst val NEXT_LINE = 134_217_728L /* c */\n"
        KotlinText.code(unterminated) shouldBe "`unterminated\nconst val NEXT_LINE = 134_217_728L  \n"
        KotlinText.withoutComments(unterminated) shouldBe "`unterminated\nconst val NEXT_LINE = 134_217_728L  \n"
    }

    /** A class under `maintenance/plan` holding [body] over an injected `LakeProperties` named `properties`. */
    private fun planReader(body: String): String =
        "package co.datapipelines.lake.maintenance.plan\n\nimport co.datapipelines.lake.LakeProperties\n\n" +
            "class PlanKeysReader(\n    private val properties: LakeProperties,\n) {\n$body\n}\n"

    /** The violations [fixture] adds over the real tree; asserts there are some and every one is on [rule]. */
    private fun redOnly(
        rule: Char,
        fixture: Map<String, String>,
    ): List<GuardViolation> {
        val merged = real.filter { it.path !in fixture } + fixture.map { (path, text) -> GuardSource(path, text) }
        val added = LakeTuningSourceGuard.violations(merged) - realViolations.toSet()
        withClue("the fixture is red: $added") { added.shouldNotBeEmpty() }
        withClue("red on rule $rule only: $added") { added.map { it.rule }.toSet() shouldBe setOf(rule) }
        return added
    }

    private fun String.replaceOnce(
        old: String,
        new: String,
    ): String {
        withClue("the fixture's anchor occurs exactly once: $old") { split(old).size shouldBe 2 }
        return replace(old, new)
    }

    private companion object {
        const val PROFILE_IMPORT = "import co.datapipelines.lake.profiles.LakeProfile"
        const val TARGET = "TARGET_FILE_BYTES"

        /** The writer's one read of the profile (#1265): it hands the profile whole to the shared COPY writer. */
        const val PROFILE_READ = "target.profile"
        const val MIN_APPEND_FILES = 10

        private const val TUNING = "co.datapipelines.lake.tuning"
        private const val PROFILES = "co.datapipelines.lake.profiles"

        /**
         * One helper outside `append/` per declaration shape rule (b) recognises (lane 956 r2 landing review, R1): shape,
         * the helper (path under the lake package, text), the import the writer adds (empty for none), the expression that
         * replaces the writer's one profile read ([PROFILE_READ]), and the constant the violation names.
         */
        @JvmStatic
        fun helperShapes(): List<Array<Any>> =
            lowerCaseOwnerShapes() +
                listOf(
                    arrayOf(
                        "an object val with a lower-case name, read through the object",
                        "profiles/ProfileDefaults.kt" to
                            "package $PROFILES\n\nobject ProfileDefaults {\n    val fileBytes = 67108864L\n}\n",
                        "",
                        "ProfileDefaults.fileBytes",
                        "ProfileDefaults.fileBytes",
                    ),
                    arrayOf(
                        "an object const val with a lower-case name, imported and read bare",
                        "profiles/ProfileDefaults.kt" to
                            "package $PROFILES\n\nobject ProfileDefaults {\n    const val fileBytes = 67108864L\n}\n",
                        "$PROFILES.ProfileDefaults.fileBytes",
                        "fileBytes",
                        "ProfileDefaults.fileBytes",
                    ),
                    arrayOf(
                        "a top-level const val read fully qualified, with no import",
                        "profiles/WriterSizes.kt" to "package $PROFILES\n\nconst val FILE_BYTES = 67108864L\n",
                        "",
                        "$PROFILES.FILE_BYTES",
                        "$PROFILES.FILE_BYTES",
                    ),
                    arrayOf(
                        "a top-level val with a lower-case name, imported and read bare",
                        "tuning/WriterSizes.kt" to "package $TUNING\n\nval fileBytes = 67108864L\n",
                        "$TUNING.fileBytes",
                        "fileBytes",
                        "$TUNING.fileBytes",
                    ),
                    arrayOf(
                        "a companion const val with a lower-case name, read through the class",
                        "profiles/WriterSizes.kt" to
                            "package $PROFILES\n\nclass WriterSizes {\n    companion object {\n" +
                            "        const val fileBytes = 67108864L\n    }\n}\n",
                        "",
                        "WriterSizes.fileBytes",
                        "WriterSizes.fileBytes",
                    ),
                )

        /** Legal owner spellings that must not hide an external tuning constant (#956 review F1). */
        private fun lowerCaseOwnerShapes(): List<Array<Any>> =
            listOf(
                arrayOf(
                    "a lower-case object owner read fully qualified",
                    "tuning/WriterSizes.kt" to "package $TUNING\n\nobject defaults { const val fileBytes = 67108864L }\n",
                    "",
                    "$TUNING.defaults.fileBytes",
                    "defaults.fileBytes",
                ),
                arrayOf(
                    "a lower-case class owner with a companion constant",
                    "tuning/WriterSizes.kt" to
                        "package $TUNING\n\nclass writerSizes { companion object { const val fileBytes = 67108864L } }\n",
                    "",
                    "$TUNING.writerSizes.fileBytes",
                    "writerSizes.fileBytes",
                ),
                arrayOf(
                    "a lower-case named companion read explicitly",
                    "tuning/WriterSizes.kt" to
                        "package $TUNING\n\nclass WriterSizes { companion object defaults { const val fileBytes = 67108864L } }\n",
                    "",
                    "$TUNING.WriterSizes.defaults.fileBytes",
                    "WriterSizes.fileBytes",
                ),
            )

        /** The main sources and their verdict, read and scanned once for the class (each test reuses them). */
        val real: List<GuardSource> by lazy { mainSources() }
        val realViolations: List<GuardViolation> by lazy { LakeTuningSourceGuard.violations(real) }

        val root: File by lazy {
            var dir: File? = File(System.getProperty("user.dir")).absoluteFile
            while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
            requireNotNull(dir) { "repository root not found" }
        }

        fun mainSources(): List<GuardSource> =
            requireNotNull(File(root, "modules").listFiles()) { "no modules directory" }
                .map { File(it, "src/main/kotlin") }
                .filter { it.isDirectory }
                .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
                .map { GuardSource(it.relativeTo(root).invariantSeparatorsPath, it.readText()) }

        fun resource(name: String): String =
            requireNotNull(LakeTuningSourceGuardTest::class.java.getResource("/lake-tuning-guard/$name")) { "missing $name" }.readText()
    }
}
