import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import java.io.File

/**
 * Spreads a module's test classes over its forked test JVMs by how long each class takes.
 *
 * Gradle deals the classes it scans to the forks in turn (`position % forks`) and never rebalances:
 * measured 2026-12-10, the integration suite's twelve forks were all busy for five minutes and one
 * ran alone at the end of sixteen. [order] lists the classes so that the same dealing gives every
 * fork an equal share of the measured seconds.
 *
 * The seconds are hints, read from the module's `test-class-seconds.txt` (written by
 * `scripts/test-class-seconds.py`). A class without a line weighs the median; a line without a class
 * is ignored. A stale file costs minutes. It can never drop, repeat or rename a test.
 */
object BalancedTestForks {
    const val SECONDS_FILE = "test-class-seconds.txt"

    private val TEST_ANNOTATION = Regex("""@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b""")
    private val NESTED_STATIC_TEST =
        Regex("""^[ \t]+(?:(?:public|internal|open|final)\s+)*class\s+(\w+Test)\b""", RegexOption.MULTILINE)
    private val LINE = Regex("""(\d+(?:\.\d+)?) ([\w.]+)""")

    /** `<seconds> <class>` per line; blank lines and `#` comments are skipped, anything else is refused. */
    fun parseSeconds(text: String): Map<String, Double> =
        text
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .associate { line ->
                val (seconds, name) =
                    requireNotNull(LINE.matchEntire(line)) { "$SECONDS_FILE: '$line' is not '<seconds> <class>'" }.destructured
                name to seconds.toDouble()
            }

    /**
     * Every test source the one-directory-per-`*Test.kt` scan would miss, as `<path>: <why>`: a class
     * [BrowserShards.unshardableSources] refuses, a JUnit test in a concrete class of any other file,
     * and a nested class the plain scan would have found by itself.
     */
    fun unscannableSources(sourceRoot: File): List<String> =
        BrowserShards.unshardableSources(sourceRoot) +
            sourceRoot
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file ->
                    val text = file.readText()
                    val path = file.relativeTo(sourceRoot).invariantSeparatorsPath
                    val stray = !file.name.endsWith("Test.kt") && "abstract class" !in text && TEST_ANNOTATION.containsMatchIn(text)
                    listOfNotNull("$path: JUnit tests outside a *Test.kt file".takeIf { stray }) +
                        NESTED_STATIC_TEST.findAll(text).map { "$path: nested class ${it.groupValues[1]} is neither `inner` nor top-level" }
                }.sorted()

    /**
     * [names], each exactly once, ordered for `position % forks` dealing: longest class first, each to
     * the fork with the least work so far. Every fork gets the same number of classes, give or take one,
     * because that is all the dealing can express.
     */
    fun order(
        names: List<String>,
        seconds: Map<String, Double>,
        forks: Int,
    ): List<String> {
        require(forks >= 1) { "fork count must be >= 1, was $forks" }
        val unique = names.distinct().sorted()
        val known = unique.mapNotNull { seconds[it] }.sorted()
        val median = if (known.isEmpty()) 1.0 else known[known.size / 2]
        val weight = unique.associateWith { seconds[it] ?: median }
        // The first `size % forks` positions of the last round are the only ones the dealing fills.
        val capacity = IntArray(forks) { unique.size / forks + if (it < unique.size % forks) 1 else 0 }
        val load = DoubleArray(forks)
        val dealt = List(forks) { mutableListOf<String>() }
        for (name in unique.sortedWith(compareByDescending<String> { weight.getValue(it) }.thenBy { it })) {
            val fork = (0 until forks).filter { dealt[it].size < capacity[it] }.minBy { load[it] }
            dealt[fork] += name
            load[fork] += weight.getValue(name)
        }
        return (0 until (capacity.maxOrNull() ?: 0)).flatMap { round -> dealt.mapNotNull { it.getOrNull(round) } }
    }
}

/**
 * Deals this module's `test` classes to [forks] JVMs in [BalancedTestForks.order]: one scan directory
 * per class, in that order. Only the scan changes; the classes still load from the test runtime classpath.
 */
fun Project.balanceTestForks(forks: Int) {
    if (forks <= 1) return
    val sources = layout.projectDirectory.dir("src/test/kotlin").asFile
    val secondsFile = layout.projectDirectory.file(BalancedTestForks.SECONDS_FILE).asFile
    val compiled =
        the<SourceSetContainer>()
            .named("test")
            .get()
            .output.classesDirs
    val scanRoot = layout.buildDirectory.dir("balanced-test-classes")
    val stage =
        tasks.register("stageBalancedTestClasses") {
            group = "verification"
            description = "Orders the test classes so that every test fork gets an equal share of the work."
            dependsOn("testClasses")
            inputs.files(compiled).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.file(secondsFile).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.property("forks", forks)
            outputs.dir(scanRoot)
            doLast {
                requireScannable(path, sources)
                val named = BrowserShards.testClassNames(sources)
                val out = scanRoot.get().asFile
                if (out.exists() && !out.deleteRecursively()) throw GradleException("Could not clear $out")
                BalancedTestForks
                    .order(named, BalancedTestForks.parseSeconds(secondsFile.readText()), forks)
                    .forEachIndexed { position, name ->
                        val relative = name.replace('.', '/') + ".class"
                        val from =
                            compiled.files.map { it.resolve(relative) }.firstOrNull { it.isFile }
                                ?: throw GradleException("$path: $name has a source file and no compiled class")
                        from.copyTo(out.resolve("%04d/%s".format(position, relative)))
                    }
            }
        }
    val count = BrowserShards.testClassNames(sources).size
    tasks.named<Test>("test") {
        dependsOn(stage)
        testClassesDirs = files((0 until count).map { position -> scanRoot.map { it.dir("%04d".format(position)) } }).builtBy(stage)
    }
}

/** Refuses a test the per-class scan would never see (a test class in a file not named after it, a nested class). */
private fun requireScannable(
    path: String,
    sources: File,
) {
    val lost = BalancedTestForks.unscannableSources(sources)
    if (lost.isNotEmpty()) throw GradleException("$path: these tests would not run:\n  ${lost.joinToString("\n  ")}")
}
