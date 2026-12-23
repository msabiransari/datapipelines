package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.support.GenericApplicationContext
import java.util.concurrent.Executors

/**
 * One server of a fleet in a JVM of its own: the packaged application over a test catalog. Its parent drives it with lines of
 * `number command arguments` on standard input, and each one is answered by `fleet-answer:number json`. The first argument
 * lists what the start itself does, because no command can arrive before the first target is prepared.
 */
internal object FleetServerProbe {
    const val ANSWER = "fleet-answer:"

    @JvmStatic
    fun main(args: Array<String>) {
        val server = FleetControls(args.first().split(','))
        Thread({ answerCommands(server) }, "fleet-console").apply { isDaemon = true }.start()
        SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .initializers(ApplicationContextInitializer<GenericApplicationContext> { server.install(it) })
            .run(*args.drop(1).toTypedArray())
    }

    /** Each command has a thread of its own, so a held one never keeps the next one waiting. */
    private fun answerCommands(server: FleetControls) {
        val workers = Executors.newCachedThreadPool { work -> Thread(work, "fleet-command").apply { isDaemon = true } }
        for (line in generateSequence(::readlnOrNull)) {
            val (number, command) = line.split(' ', limit = 2)
            workers.execute {
                println("$ANSWER$number ${answer(server, command.split(' '))}")
                System.out.flush()
            }
        }
    }

    private fun answer(
        server: FleetControls,
        command: List<String>,
    ): JsonNode =
        try {
            server.run(command)
        } catch (
            // The parent must hear that a command broke. Its text may hold stored values, so only the type is given.
            @Suppress("TooGenericExceptionCaught") failure: Exception,
        ) {
            val causes = generateSequence<Throwable>(failure) { it.cause }.map { it.javaClass.simpleName }
            ObjectMapper().createObjectNode().put("broken", causes.joinToString("/"))
        }
}
