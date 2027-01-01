/**
 * POM spellings observed in the locked production graph, reviewed for #677 on 2026-10-24.
 * Keys are exact names, deliberately not fuzzy matches. Every active spelling must be used.
 * Texts are vendored from SPDX's canonical license-list-data; builds never fetch them.
 */
object ThirdPartyLicenseAllowlist {
    // SPDX text snapshot: https://github.com/spdx/license-list-data/tree/31ba1a50e5397e00a304dbadc76531740e89ee48/text

    /** Sources of the verbatim texts in gradle/licenses; exceptions have their own text. */
    fun source(id: String): String =
        when (id) {
            "LicenseRef-Oracle-FUTC" -> "https://www.oracle.com/downloads/licenses/oracle-free-license.html"

            // #747: utf8proc's Unicode data notice has no SPDX text; vendored from DuckDB's copy.
            "LicenseRef-utf8proc-Unicode-data" -> "https://github.com/duckdb/duckdb/blob/v2.0.1/third_party/utf8proc/LICENSE"

            else -> "https://spdx.org/licenses/$id.html"
        }

    /** Optional-driver spellings are active only for the corresponding build flag. */
    fun mappings(
        mysql: Boolean,
        oracle: Boolean,
    ): Map<String, String> =
        buildMap {
            // Spring, Jackson, Kotlin, Netty and the other Apache-licensed runtime components.
            listOf(
                "Apache 2", // RoaringBitmap (#785).
                "Apache 2.0", // error_prone_annotations (#785).
                "Apache License 2.0",
                "Apache License Version 2.0",
                "Apache License, Version 2.0",
                "Apache License, version 2.0",
                "Apache-2.0",
                "The Apache License, Version 2.0",
                "The Apache Software License, Version 2.0",
            ).forEach { put(it, "Apache-2.0") }
            // CommonMark and PostgreSQL declare this spelling in their POMs.
            put("BSD-2-Clause", "BSD-2-Clause")
            put("BSD 2-Clause License", "BSD-2-Clause") // zstd-jni, via parquet-hadoop (#785).
            put("BSD-3-Clause", "BSD-3-Clause") // ASM.
            // threeten-extra 1.7.1, via iceberg-data: upstream tag v1.7.1/LICENSE.txt is the three-clause BSD text.
            put("BSD 3-clause", "BSD-3-Clause")
            // SPDX explicitly identifies EDL 1.0 as BSD-3-Clause; Jakarta's two spellings.
            put("EDL 1.0", "BSD-3-Clause")
            put("Eclipse Distribution License - v 1.0", "BSD-3-Clause")
            put("EPL 1.0", "EPL-1.0") // H2's second declared licence.
            put("EPL 2.0", "EPL-2.0") // Jakarta.
            put("Eclipse Public License, Version 2.0", "EPL-2.0") // jts-core (with EDL 1.0), via parquet-column (#785).
            put("EPL-2.0", "EPL-2.0") // Logback.
            put("GNU Lesser General Public License, Version 3", "LGPL-3.0-only") // Argon2.
            put("GPL2 w/ CPE", "GPL-2.0-only WITH Classpath-exception-2.0") // Jakarta.
            put("LGPL-2.1-only", "LGPL-2.1-only") // Logback.
            put("LGPL-2.1-or-later", "LGPL-2.1-or-later") // JNA's alternative licence.
            listOf("MIT", "MIT License", "The MIT License").forEach { put(it, "MIT") }
            put("MIT-0", "MIT-0") // Reactive Streams.
            put("MPL 2.0", "MPL-2.0") // H2's first declared licence.
            put("Public Domain, per Creative Commons CC0", "CC0-1.0") // HdrHistogram, LatencyUtils.
            put("Universal Permissive License, Version 1.0", "UPL-1.0") // GraalVM and both isolates.
            if (mysql) {
                put(
                    "The GNU General Public License, v2 with Universal FOSS Exception, v1.0",
                    "GPL-2.0-only WITH Universal-FOSS-exception-1.0",
                )
            }
            if (oracle) {
                // FUTC has no SPDX-listed identifier. A local SPDX LicenseRef preserves its identity.
                put("Oracle Free Use Terms and Conditions (FUTC)", "LicenseRef-Oracle-FUTC")
            }
        }

    /** Reviewed POM spellings active in `:modules:pages-store`'s operator runtimeClasspath (#1350). */
    fun pagesStoreMappings(): Map<String, String> =
        buildMap {
            listOf(
                "Apache License, Version 2.0",
                "The Apache License, Version 2.0",
                "The Apache Software License, Version 2.0",
                "Apache-2.0",
            ).forEach { put(it, "Apache-2.0") }
            put("BSD-2-Clause", "BSD-2-Clause")
            put("EPL 2.0", "EPL-2.0")
            put("EPL-2.0", "EPL-2.0")
            put("GPL2 w/ CPE", "GPL-2.0-only WITH Classpath-exception-2.0")
            put("LGPL-2.1-only", "LGPL-2.1-only")
            put("MIT", "MIT")
            put("The MIT License", "MIT")
            put("MIT-0", "MIT-0")
        }
}
