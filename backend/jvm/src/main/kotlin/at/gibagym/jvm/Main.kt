package at.gibagym.jvm

import at.gibagym.core.*
import at.gibagym.storage.DataExporter
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.spec.SecretKeySpec

fun main(args: Array<String>) = runBlocking {
    require(args.isNotEmpty()) { "Commands: demo [directory] | profiles <db> | export <db> <profile> <json|csv> <file> | delete-profile <db> <profile> | maintain <db>" }
    val encodedKey = System.getenv("GIBAGYM_KEY_BASE64")
    val key = if (encodedKey != null) {
        val bytes = Base64.getDecoder().decode(encodedKey)
        require(bytes.size == 32) { "GIBAGYM_KEY_BASE64 must encode 32 random bytes" }
        SecretKeySpec(bytes, "AES").also { bytes.fill(0) }
    } else {
        require(args[0] == "demo") { "Set GIBAGYM_KEY_BASE64 using a secret manager" }
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
    if (args[0] == "demo") {
        val root = Path.of(args.getOrElse(1) { "runtime" })
        Files.createDirectories(root)
        val dir = Files.createTempDirectory(root, "gibagym-")
        val backend = GymBackend(openRepository(dir.resolve("training.db"), key), requireMeasuredRest = true)
        try {
            val profile = backend.createProfile("Demo Athlete", "demo-v1")
            val config = SignalConfig(1000, listOf(ChannelConfig("target", "Biceps"), ChannelConfig("synergist", "Brachioradialis")))
            var seq = 0L
            var time = 0L
            val ingestNanos = mutableListOf<Long>()
            suspend fun samples(count: Int, target: Double, synergist: Double, consume: suspend (SensorBatch) -> Unit) {
                repeat(count / 20) {
                    val b = SensorBatch("demo", seq++, time, 1000,
                        List(20) { SampleFrame(mapOf("target" to target, "synergist" to synergist)) })
                    consume(b)
                    time += 20_000
                }
            }
            suspend fun trainingBatch(batch: SensorBatch) {
                val start = System.nanoTime()
                backend.ingest(batch)
                ingestNanos.add(System.nanoTime() - start)
            }
            backend.beginCalibration(profile.id, config)
            samples(1200, .02, .03, backend::calibrateRest)
            backend.finishRestCalibration()
            samples(3500, 1.5, 1.0, backend::calibrate)
            val mvc = backend.finishCalibration()
            seq = 0; time = 0
            val workout = backend.startWorkout(profile.id,
                Exercise("biceps-curl", "Biceps Curl", "target", listOf("synergist")), mvc.id,
                source = MeasurementSource.SIMULATION)
            samples(300, 0.0, 0.0, ::trainingBatch)
            repeat(3) { samples(800, .9, .25, ::trainingBatch); samples(500, 0.0, 0.0, ::trainingBatch) }
            backend.stopWorkout()
            val export = backend.exportSession(profile.id, workout.id)
            Files.newBufferedWriter(dir.resolve("training.json")).use { DataExporter.jsonSession(export, workout.id, it) }
            Files.newBufferedWriter(dir.resolve("training.csv")).use { DataExporter.csvSession(export, workout.id, it) }
            check(backend.repetitions(workout.id).size == 3)
            val timings = ingestNanos.sorted()
            println("Synthetic ingest latency: p95=%.3f ms, max=%.3f ms (not BLE/UI end-to-end latency)".format(
                timings[((timings.size - 1) * .95).toInt()] / 1e6, timings.last() / 1e6))
            println("Processed 3 repetitions; encrypted database and JSON/CSV exports: ${dir.toAbsolutePath()}")
            if (encodedKey == null) println("Demo uses an ephemeral in-memory key; database cannot be reopened after exit.")
        } finally { backend.shutdown() }
    } else {
        require(args.size >= 2)
        openRepository(Path.of(args[1]), key).use { repository ->
            when (args[0]) {
                "profiles" -> repository.profiles().forEach { println(it.id) }
                "export" -> {
                    require(args.size == 5 && args[3] in listOf("json", "csv"))
                    val data = repository.exportProfile(args[2], System.currentTimeMillis())
                    // Fail if destination exists; exports contain sensitive plaintext.
                    Files.newBufferedWriter(Path.of(args[4]), java.nio.file.StandardOpenOption.CREATE_NEW).use {
                        if (args[3] == "json") DataExporter.json(data, it) else DataExporter.csv(data, it)
                    }
                }
                "delete-profile" -> { require(args.size == 3); repository.deleteProfile(args[2]) }
                "maintain" -> repository.applyRetention(System.currentTimeMillis(), RetentionPolicy())
                else -> error("Unknown command")
            }
        }
    }
}
