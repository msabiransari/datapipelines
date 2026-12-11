/** A reviewed statically linked component; expressions preserve upstream alternatives and combined terms. */
data class DuckDbComponent(
    val name: String,
    val spdx: String,
    val source: String,
    val attribution: String = "",
    /** The direct dependencies that pull a transitive component in; empty for a direct one. */
    val via: String = "",
)

/** Extension licensing is bound to the exact source commit recorded in the binary footer. */
data class DuckDbExtensionLicense(
    val commit: String,
    val repository: String,
    val spdx: String,
    val copyright: String,
    val components: List<DuckDbComponent>,
)

/** One row of a committed closure file: a port or DuckDB part the pinned build compiles in, or a build-only tool. */
data class DuckDbClosureEntry(
    val port: String,
    val version: String,
    val spdx: String,
    val source: String,
    val kind: String,
)

/** The reconstructed closure of one extension (deploy/duckdb-extension-ports), bound to its footer commit. */
data class DuckDbClosure(
    val commit: String,
    val baseline: String,
    val overlays: String,
    val features: String,
    val entries: List<DuckDbClosureEntry>,
)

/** A non-POM distribution row, resolved entirely from committed inputs. */
data class DuckDbExtensionNotice(
    val name: String,
    val core: String,
    val license: DuckDbExtensionLicense,
    val closure: DuckDbClosure,
) {
    val coordinate: String get() = "duckdb-extension:$name:v$core+${license.commit}"
    val source: String get() = "${license.repository}/tree/${license.commit}"
}

/**
 * Reviewed for #747, and again for #1229, against each component's licence and notice files at the pinned source in
 * its closure row: vcpkg ports at the resolution of DuckDB v2.0.1's extension builds (microsoft/vcpkg
 * cd61e1e26a038e82d6550a3ebbe0fbbfe7da78e3 plus overlays), DuckDB's own third_party code at v2.0.1 (httpfs, aws and
 * iceberg link duckdb_static; avro links only DuckDB's C++ API shim), and code vendored inside ports.
 * Public-domain parts (lookup3, st.c) carry attribution only. The closure files are the reconstruction;
 * read() refuses any shipped closure row without an entry here and any entry the closure lacks.
 */
object DuckDbExtensionLicenses {
    private const val CORE_TREE = "https://github.com/duckdb/duckdb/tree/v"

    /** The tag this inventory was reviewed at; [read] refuses it unless it is the Dockerfile's (= the catalog's) core. */
    private const val CORE = "${CORE_TREE}2.0.1"
    private const val CORE_COMPONENTS = 3
    private const val AMAZON = "Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved."
    private const val BUILD_ONLY = "build-only"
    private const val ROW_FIELDS = 5
    private val kinds = setOf("linked", "header-only", BUILD_ONLY)
    private val reviewed: Map<String, DuckDbComponent> =
        listOf(
            port(
                "avro-c",
                "Apache-2.0",
                "duckdb/duckdb-avro-c/tree/aad036b7ad5d1eb183e68162132cf85e3bfba138",
                "Apache Avro. Copyright 2010 The Apache Software Foundation. This product includes software developed at " +
                    "The Apache Software Foundation (https://www.apache.org/). st.c: public domain hash table by Peter Moore @ UCB.",
            ),
            port("aws-c-auth", "Apache-2.0", "awslabs/aws-c-auth/tree/v0.10.3", "AWS C Auth. $AMAZON"),
            port("aws-c-cal", "Apache-2.0", "awslabs/aws-c-cal/tree/v0.9.14", "AWS C Cal. $AMAZON"),
            port(
                "aws-c-common",
                "Apache-2.0 AND MIT",
                "awslabs/aws-c-common/tree/v0.14.0",
                "AWS C Common. Copyright 2018 Amazon.com, Inc. or its affiliates. All Rights Reserved. Includes cJSON 1.7.19, " +
                    "Copyright (c) 2009-2017 Dave Gamble and cJSON contributors, and libcbor 0.13.0, Copyright (c) 2014-2017 " +
                    "Pavel Kalvoda (MIT). lookup3: public domain, by Bob Jenkins.",
            ),
            port("aws-c-compression", "Apache-2.0", "awslabs/aws-c-compression/tree/v0.3.2", "AWS C Compression. $AMAZON"),
            port("aws-c-event-stream", "Apache-2.0", "awslabs/aws-c-event-stream/tree/v0.7.1", "AWS C Event Stream. $AMAZON"),
            port("aws-c-http", "Apache-2.0", "awslabs/aws-c-http/tree/v0.11.0", "AWS C Http. $AMAZON"),
            port(
                "aws-c-io",
                "Apache-2.0",
                "awslabs/aws-c-io/tree/v0.27.2",
                "AWS C Io. $AMAZON The source/pkcs11/v2.40/pkcs11.h header file is based on Public Domain content from " +
                    "https://github.com/latchset/pkcs11-headers",
            ),
            port("aws-c-mqtt", "Apache-2.0", "awslabs/aws-c-mqtt/tree/v0.16.0", "AWS C Mqtt. $AMAZON"),
            port("aws-c-s3", "Apache-2.0", "awslabs/aws-c-s3/tree/v0.12.6", AMAZON),
            port("aws-c-sdkutils", "Apache-2.0", "awslabs/aws-c-sdkutils/tree/v0.2.5", AMAZON),
            port(
                "aws-checksums",
                "Apache-2.0 AND BSD-2-Clause",
                "awslabs/aws-checksums/tree/v0.2.11",
                "Includes xxHash, Copyright (C) 2012-2023 Yann Collet (BSD-2-Clause).",
            ),
            port(
                "aws-crt-cpp",
                "Apache-2.0",
                "awslabs/aws-crt-cpp/tree/v0.40.1",
                "AWS Crt Cpp. Copyright 2018 Amazon.com, Inc. or its affiliates. All Rights Reserved.",
            ),
            port(
                "aws-sdk-cpp",
                "Apache-2.0 AND MIT AND Zlib",
                "aws/aws-sdk-cpp/tree/1.11.820",
                "AWS SDK for C++. $AMAZON This product includes software developed by Amazon Technologies, Inc " +
                    "(http://www.amazon.com/). Includes TinyXml2, original code by Lee Thomason (www.grinninglizard.com), " +
                    "Zlib, modified by Amazon; and cJSON, Copyright (c) 2009-2017 Dave Gamble and cJSON contributors (MIT).",
            ),
            DuckDbComponent(
                "bzip2",
                "bzip2-1.0.6",
                "https://sourceware.org/pub/bzip2/bzip2-1.0.8.tar.gz",
                "Copyright (C) 1996-2019 Julian R Seward. All rights reserved.",
            ),
            port(
                "curl",
                "curl AND ISC AND BSD-3-Clause",
                "curl/curl/tree/curl-8_21_0",
                "Copyright (c) 1996 - 2026, Daniel Stenberg, <daniel@haxx.se>, and many contributors, see the THANKS file.",
            ),
            port(
                "jansson",
                "MIT AND dtoa",
                "akheron/jansson/tree/v2.15.0",
                "Copyright (c) 2009-2024 Petri Lehtinen <petri@digip.org>. dtoa.c: the author of this software is David M. Gay; " +
                    "Copyright (c) 1991, 2000, 2001 by Lucent Technologies. lookup3: public domain, by Bob Jenkins.",
            ),
            port("liblzma", "0BSD", "tukaani-project/xz/tree/v5.8.3", "Copyright (C) The XZ Utils authors and contributors"),
            port("openssl", "Apache-2.0", "openssl/openssl/tree/openssl-3.6.3", ""),
            port("roaring", "Apache-2.0 OR MIT", "RoaringBitmap/CRoaring/tree/v4.7.1", "Copyright 2016-2022 The CRoaring authors"),
            port(
                "s2n",
                "Apache-2.0",
                "aws/s2n-tls/tree/v1.7.3",
                "s2n. Copyright 2014-2015 Amazon.com, Inc. or its affiliates. All Rights Reserved.",
            ),
            port("snappy", "BSD-3-Clause", "google/snappy/tree/1.2.2", "Copyright 2011, Google Inc."),
            port("zlib", "Zlib", "madler/zlib/tree/v1.3.2", "(C) 1995-2026 Jean-loup Gailly and Mark Adler"),
            port(
                "zstd",
                "BSD-3-Clause OR GPL-2.0-only",
                "facebook/zstd/tree/v1.5.7",
                "Copyright (c) Meta Platforms, Inc. and affiliates. All rights reserved.",
            ),
            DuckDbComponent("duckdb", "MIT", CORE, "Copyright 2018-2026 Stichting DuckDB Foundation"),
            core(
                "concurrentqueue",
                "(BSD-2-Clause OR BSL-1.0) AND Zlib",
                "Copyright (c) 2013-2016, Cameron Desrochers. Lightweight semaphore: Copyright (c) 2015 Jeff Preshing (zlib).",
            ),
            core("fast_float", "MIT", ""),
            core("fmt", "MIT", "Copyright (c) 2012 - present, Victor Zverovich"),
            core("httplib", "MIT", "Copyright (c) 2017 yhirose"),
            core(
                "hyperloglog",
                "MIT AND BSD-3-Clause",
                "Copyright (c) 2012 Art.sy, Inc. Redis HyperLogLog and SDS: Copyright (c) 2006-2015, Salvatore Sanfilippo; " +
                    "Copyright (c) 2015, Oran Agra; Copyright (c) 2015, Redis Labs, Inc.",
            ),
            core("jaro_winkler", "MIT", "Copyright © 2022 Max Bachmann"),
            core(
                "jemalloc",
                "BSD-2-Clause",
                "Copyright (C) 2002-present Jason Evans <jasone@canonware.com>. Copyright (C) 2007-2012 Mozilla Foundation. " +
                    "Copyright (C) 2009-present Facebook, Inc.",
            ),
            core("mbedtls", "Apache-2.0 OR GPL-2.0-or-later", "Copyright The Mbed TLS Contributors"),
            core(
                "miniz",
                "MIT",
                "Copyright 2013-2014 RAD Game Tools and Valve Software. Copyright 2010-2014 Rich Geldreich and Tenacious Software LLC.",
            ),
            core("pcg", "MIT", "Copyright (c) 2014-2017 Melissa O'Neill and PCG Project contributors"),
            core("pdqsort", "Zlib", "Copyright (c) 2021 Orson Peters <orsonpeters@gmail.com>"),
            core("re2", "BSD-3-Clause", "Copyright (c) 2009 The RE2 Authors. All rights reserved."),
            core("ska_sort", "BSL-1.0", "Copyright Malte Skarupke 2016."),
            core(
                "utf8proc",
                "MIT AND LicenseRef-utf8proc-Unicode-data",
                "Copyright (c) 2014-2019 by Steven G. Johnson, Jiahao Chen, Tony Kelman, Jonas Fonseca, " +
                    "and other contributors. Copyright (c) 2009, 2013 Public Software Group e. V., Berlin, Germany. " +
                    "Unicode data: Copyright (c) 1991-2007 Unicode, Inc.",
            ),
            core("vergesort", "MIT", "Copyright (c) 2015 Morwenn <morwenn29@hotmail.fr>"),
            core("yyjson", "MIT", "Copyright (c) 2020 YaoYuan <ibireme@gmail.com>"),
            core("zstd", "BSD-3-Clause", "Copyright (c) 2016-present, Facebook, Inc. All rights reserved."),
        ).associateBy { it.name }

    /**
     * Components an extension links at another release than [reviewed]'s, keyed `name@release`: DuckDB builds the
     * extensions in groups, each with its own merged manifest, so one name resolves to different releases (#1229).
     */
    private val otherReleases: Map<String, DuckDbComponent> =
        mapOf(
            "openssl@3.6.0" to port("openssl", "Apache-2.0", "openssl/openssl/tree/openssl-3.6.0", ""),
            "zlib@1.3.1" to port("zlib", "Zlib", "madler/zlib/tree/v1.3.1", "(C) 1995-2022 Jean-loup Gailly and Mark Adler"),
        )
    private val awsSdk =
        listOf(
            "aws-c-auth",
            "aws-c-cal",
            "aws-c-common",
            "aws-c-compression",
            "aws-c-event-stream",
            "aws-c-http",
            "aws-c-io",
            "aws-c-mqtt",
            "aws-c-s3",
            "aws-c-sdkutils",
            "aws-checksums",
            "aws-crt-cpp",
            "s2n",
        )
    private val avroCodecs = listOf("jansson", "liblzma", "snappy")
    private val duckdbCore =
        listOf(
            "concurrentqueue",
            "fast_float",
            "fmt",
            "jaro_winkler",
            "jemalloc",
            "mbedtls",
            "re2",
            "utf8proc",
            "yyjson",
            "zstd",
        ).map { "duckdb/$it" }

    /** DuckDB's sort and sketch code, which aws and iceberg link and httpfs does not. */
    private val duckdbSort = listOf("hyperloglog", "pcg", "pdqsort", "ska_sort", "vergesort").map { "duckdb/$it" }
    private val knownIds =
        setOf(
            "0BSD",
            "Apache-2.0",
            "BSD-2-Clause",
            "BSD-3-Clause",
            "BSL-1.0",
            "GPL-2.0-only",
            "GPL-2.0-or-later",
            "ISC",
            "LicenseRef-utf8proc-Unicode-data",
            "MIT",
            "Zlib",
            "bzip2-1.0.6",
            "curl",
            "dtoa",
        )
    private val platforms = setOf("linux_amd64", "linux_arm64")

    /** Every distributed extension needs its own reviewed entry, including every component its closure compiles in. */
    fun inventory(): Map<String, DuckDbExtensionLicense> =
        mapOf(
            "httpfs" to
                license(
                    "httpfs",
                    "f71cfdb4bf",
                    "2018-2025",
                    components(
                        "" to listOf("curl", "duckdb", "openssl"),
                        "curl" to listOf("zlib"),
                        "duckdb" to duckdbCore + "duckdb/httplib",
                    ),
                ),
            "aws" to
                license(
                    "aws",
                    "9ba41b09a0",
                    "2018-2025",
                    components(
                        "" to listOf("aws-sdk-cpp", "curl", "duckdb", "openssl", "zlib"),
                        "aws-sdk-cpp" to awsSdk,
                        "duckdb" to duckdbCore + duckdbSort,
                    ),
                ),
            "iceberg" to
                license(
                    "iceberg",
                    "f979b5b28a",
                    "2018-2025",
                    components(
                        "" to listOf("aws-sdk-cpp", "curl", "duckdb", "openssl@3.6.0", "roaring", "zlib") + avroCodecs,
                        "aws-sdk-cpp" to awsSdk,
                        "duckdb" to duckdbCore + duckdbSort + "duckdb/miniz",
                    ),
                ),
            "avro" to
                license(
                    "avro",
                    "4176191c96",
                    "2018-2024",
                    components(
                        "" to listOf("avro-c", "bzip2", "duckdb", "zlib@1.3.1", "zstd") + avroCodecs,
                    ),
                ),
        )

    /** Rejects unknown identifiers and unbalanced groups even when a caller supplies a permissive text resolver. */
    fun licenseIds(expression: String): List<String> {
        val ids = expression.split(Regex("[()]| (?:AND|OR|WITH) ")).map(String::trim).filter(String::isNotEmpty)
        val depths =
            expression.runningFold(0) { depth, char ->
                depth +
                    if (char == '(') {
                        1
                    } else if (char == ')') {
                        -1
                    } else {
                        0
                    }
            }
        check(ids.isNotEmpty() && ids.all { it in knownIds } && depths.all { it >= 0 } && depths.last() == 0) {
            "Unknown DuckDB component licence: $expression"
        }
        return ids
    }

    /**
     * Validates version, names, platform coverage, commit annotations, closures and reviewed licences offline.
     *
     * [jdbcVersion] is the version catalog's `duckdb-jdbc` — the ONE hand-edited DuckDB version (#781). The
     * Dockerfile's core ARG must be its first three components, the reviewed `duckdb` source tags must name
     * that core, and every `duckdb`/`duckdb/` closure row must carry it. [CORE] stays a hand declaration: the
     * inventory was REVIEWED at that tag, so deriving it would claim a review nobody did — a catalog bump
     * stops here until the review is redone.
     */
    fun read(
        dockerfile: String,
        checksumFile: String,
        closures: Map<String, String>,
        jdbcVersion: String,
        inventory: Map<String, DuckDbExtensionLicense>,
    ): List<DuckDbExtensionNotice> {
        val versions = Regex("(?m)^ARG DUCKDB_CORE_VERSION=([^\\s]+)$").findAll(dockerfile).toList()
        check(versions.size == 1) { "Dockerfile must declare exactly one DUCKDB_CORE_VERSION" }
        val version = versions.single().groupValues[1]
        check(version.matches(Regex("[0-9]+(?:\\.[0-9]+)+"))) { "Invalid DUCKDB_CORE_VERSION: $version" }
        check(jdbcVersion.matches(Regex("[0-9]+(?:\\.[0-9]+){2,}"))) { "Invalid catalog duckdb-jdbc version: $jdbcVersion" }
        val jdbcCore = jdbcVersion.split('.').take(CORE_COMPONENTS).joinToString(".")
        check(version == jdbcCore) {
            "DUCKDB_CORE_VERSION $version is not the core of the catalog's duckdb-jdbc $jdbcVersion (expected $jdbcCore)"
        }
        val loops = Regex("for ext in ([a-z0-9_ ]+); do").findAll(dockerfile).toList()
        check(loops.size == 1) { "Dockerfile must declare exactly one DuckDB extension loop" }
        val names =
            loops
                .single()
                .groupValues[1]
                .split(' ')
                .filter(String::isNotBlank)
        check(names.isNotEmpty() && names.distinct().size == names.size) { "Duplicate or empty DuckDB extension names: $names" }
        val (commits, paths) = checksums(checksumFile, version)
        val expected = names.flatMap { name -> platforms.map { "v$version/$it/$name.duckdb_extension" } }.toSet()
        check(paths.size == paths.distinct().size) { "Duplicate DuckDB checksum entries: $paths" }
        check(paths.toSet() == expected) {
            "DuckDB checksum coverage mismatch: missing=${expected - paths.toSet()}, unexpected=${paths.toSet() - expected}"
        }
        mismatch("commit annotations", names.toSet(), commits.keys)
        mismatch("licence inventory", names.toSet(), inventory.keys)
        mismatch("closure files", names.toSet(), closures.keys)
        return names.sorted().map { name ->
            val license = inventory.getValue(name)
            check(license.commit == commits.getValue(name)) { "DuckDB licence commit mismatch for $name: ${commits.getValue(name)}" }
            licenseIds(license.spdx)
            license.components.forEach { licenseIds(it.spdx) }
            license.components.filter { isCorePart(it.name) }.forEach { component ->
                val tag = "$CORE_TREE$version"
                check(component.source == tag || component.source.startsWith("$tag/")) {
                    "DuckDB reviewed licence tag is not core v$version for $name: ${component.name} (${component.source})"
                }
            }
            val closure = closure(name, closures.getValue(name))
            closure.entries.filter { isCorePart(it.port) }.forEach { entry ->
                check(entry.version == version) {
                    "DuckDB closure row names core ${entry.version}, not v$version, for $name: ${entry.port}"
                }
            }
            check(closure.commit == license.commit) { "DuckDB closure commit mismatch for $name: ${closure.commit} vs ${license.commit}" }
            reconcile(name, closure, license.components)
            DuckDbExtensionNotice(name, version, license, closure)
        }
    }

    /** DuckDB itself and its `third_party` directories — the parts whose version IS the core version. */
    private fun isCorePart(name: String): Boolean = name == "duckdb" || name.startsWith("duckdb/")

    private fun mismatch(
        what: String,
        names: Set<String>,
        keys: Set<String>,
    ) = check(keys == names) { "DuckDB $what mismatch: missing=${names - keys}, unexpected=${keys - names}" }

    private fun reconcile(
        name: String,
        closure: DuckDbClosure,
        components: List<DuckDbComponent>,
    ) {
        val byName = components.associateBy { it.name }
        check(byName.size == components.size) { "Duplicate DuckDB inventory component for $name" }
        val shipped = closure.entries.filter { it.kind != BUILD_ONLY }
        shipped.forEach { entry ->
            val component = byName[entry.port] ?: error("DuckDB closure entry without a reviewed licence for $name: ${entry.port}")
            check(component.spdx == entry.spdx && component.source == entry.source) {
                "DuckDB closure entry differs from its reviewed licence for $name: ${entry.port} (${entry.spdx}, ${entry.source})"
            }
        }
        val absent = (byName.keys - shipped.map { it.port }.toSet()).sorted()
        check(absent.isEmpty()) { "DuckDB inventory component not in closure for $name: ${absent.first()}" }
    }

    /** One header, then sorted unique rows; a build-only row follows the `# why:` line that justifies it. */
    private fun closure(
        name: String,
        text: String,
    ): DuckDbClosure {
        val lines = text.removeSuffix("\n").split('\n')
        val header =
            checkNotNull(
                Regex("# ([a-z0-9_]+) commit=([a-f0-9]{7,40}) baseline=([a-f0-9]{40}) overlays=(\\S+) features=(\\S+)")
                    .matchEntire(lines.first())
                    ?.takeIf { it.groupValues[1] == name && text.endsWith("\n") },
            ) { "Invalid DuckDB closure header for $name: ${lines.first()}" }
        val entries = mutableListOf<DuckDbClosureEntry>()
        lines.drop(1).forEachIndexed { index, line ->
            if (line.startsWith("# why: ")) return@forEachIndexed
            val fields = line.split('\t')
            check(fields.size == ROW_FIELDS && fields.none(String::isBlank)) { "Invalid DuckDB closure row for $name: $line" }
            val (port, version, spdx) = fields
            val (source, kind) = fields.takeLast(2)
            check(kind in kinds) { "Invalid DuckDB closure row for $name: $line" }
            check(kind != BUILD_ONLY || lines[index].startsWith("# why: $port ")) {
                "DuckDB build-only row without a why comment for $name: $port"
            }
            entries.add(DuckDbClosureEntry(port, version, spdx, source, kind))
        }
        val ports = entries.map { it.port }
        check(ports == ports.distinct().sorted()) { "DuckDB closure rows must be sorted and unique for $name" }
        val (_, commit, baseline) = header.groupValues.drop(1)
        val (overlays, features) = header.groupValues.takeLast(2)
        return DuckDbClosure(commit, baseline, overlays, features, entries)
    }

    private fun checksums(
        checksumFile: String,
        version: String,
    ): Pair<Map<String, String>, List<String>> {
        val commits = mutableMapOf<String, String>()
        val paths = mutableListOf<String>()
        checksumFile.lineSequence().filter(String::isNotBlank).forEach { line ->
            if (line.startsWith('#')) {
                if (line.contains("commit=")) {
                    val match = Regex("# ([a-z0-9_]+) commit=([a-f0-9]{7,40})").matchEntire(line)
                    check(match != null) { "Invalid DuckDB commit annotation: $line" }
                    val name = match.groupValues[1]
                    check(commits.put(name, match.groupValues[2]) == null) { "Duplicate DuckDB commit annotation: $name" }
                }
            } else {
                val match =
                    Regex("[a-f0-9]{64}  (v$version/(?:linux_amd64|linux_arm64)/[a-z0-9_]+\\.duckdb_extension)")
                        .matchEntire(line)
                check(match != null) { "Invalid DuckDB checksum entry for core v$version: $line" }
                paths.add(match.groupValues[1])
            }
        }
        return commits to paths
    }

    private fun port(
        name: String,
        spdx: String,
        tree: String,
        attribution: String,
    ) = DuckDbComponent(name, spdx, "https://github.com/$tree", attribution)

    private fun core(
        directory: String,
        spdx: String,
        attribution: String,
    ) = DuckDbComponent("duckdb/$directory", spdx, "$CORE/third_party/$directory", attribution)

    private fun components(vararg groups: Pair<String, List<String>>): List<DuckDbComponent> =
        groups.flatMap { (via, names) ->
            names.map { name ->
                checkNotNull(reviewed[name] ?: otherReleases[name]) { "No reviewed DuckDB component: $name" }.copy(via = via)
            }
        }

    private fun license(
        name: String,
        commit: String,
        years: String,
        components: List<DuckDbComponent>,
    ): DuckDbExtensionLicense =
        DuckDbExtensionLicense(
            commit,
            "https://github.com/duckdb/duckdb-$name",
            "MIT",
            "Copyright $years Stichting DuckDB Foundation",
            components,
        )
}
