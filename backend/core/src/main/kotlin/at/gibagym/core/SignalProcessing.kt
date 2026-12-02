package at.gibagym.core

import kotlin.math.*

internal class ChannelFilter(private val config: SignalConfig) {
    private val squares = DoubleArray(config.windowSamples)
    private var index = 0
    private var count = 0
    private var sum = 0.0
    private var previousInput = 0.0
    private var previousOutput = 0.0
    private var initialized = false
    private val alpha = (1.0 / (2 * PI * config.highPassHz)).let { it / (it + 1.0 / config.sampleRateHz) }
    val ready: Boolean get() = count >= squares.size
    fun accept(value: Double): Pair<Double, Double> {
        val processed = if (config.mode == SignalMode.ENVELOPE) abs(value) else {
            val y = if (initialized) alpha * (previousOutput + value - previousInput) else 0.0
            previousInput = value
            previousOutput = y
            initialized = true
            y
        }
        sum -= squares[index]
        squares[index] = processed * processed
        sum += squares[index]
        index = (index + 1) % squares.size
        count = min(count + 1, squares.size)
        return processed to sqrt(max(0.0, sum) / count)
    }
}

/** Stateful input gate. Rejects malformed/reordered batches before mutating signal state. */
internal class BatchGate(private val config: SignalConfig) {
    private var stream: String? = null
    private var sequence: Long? = null
    private var lastSample: Long? = null
    fun accept(batch: SensorBatch): Long {
        require(identifier(batch.streamId)) { "Invalid stream id" }
        require(batch.sequence in 0..0xffffffffL && batch.firstSampleMicros >= 0)
        require(batch.sampleRateHz == config.sampleRateHz) { "Unexpected sample rate" }
        require(batch.frames.size in 1..512) { "Batch must contain 1..512 aligned frames" }
        val ids = config.channels.map { it.id }.toSet()
        for (frame in batch.frames) {
            require(frame.values.keys == ids) { "Missing or unknown channel" }
            for (channel in config.channels) {
                val value = frame.values.getValue(channel.id)
                require(value.isFinite() && value in channel.minValue..channel.maxValue) { "Invalid sample" }
            }
        }
        val duration = ((batch.frames.size - 1) * 1_000_000.0 / config.sampleRateHz).roundToLong()
        require(batch.firstSampleMicros <= Long.MAX_VALUE - duration - 1_000_000L) { "Timestamp overflow" }
        val last = batch.firstSampleMicros + duration
        require(stream == null || stream == batch.streamId) { "New connection requires a new workout/calibration" }
        var lost = 0L
        if (sequence != null) {
            val delta = (batch.sequence - sequence!! + 0x1_0000_0000L) % 0x1_0000_0000L
            require(delta in 1..0x7fffffffL) { "Duplicate or out-of-order sequence" }
            require(batch.firstSampleMicros > lastSample!!) { "Non-monotonic timestamp" }
            val expected = lastSample!! + (1_000_000.0 / config.sampleRateHz).roundToLong()
            val discontinuous = abs(batch.firstSampleMicros - expected) > max(2L, (500_000.0 / config.sampleRateHz).roundToLong())
            lost = max(delta - 1, if (discontinuous) 1L else 0L)
        }
        stream = batch.streamId
        sequence = batch.sequence
        lastSample = last
        return lost
    }
}

/** One uninterrupted capture with the same preprocessing as live mode. */
private class CalibrationCapture(private val config: SignalConfig) {
    private var filters = config.channels.associate { it.id to ChannelFilter(config) }
    val windows = config.channels.associate { it.id to mutableListOf<Double>() }
    private var firstMicros: Long? = null
    private var endMicros = 0L
    private var clipped = false
    private var samples = 0L
    val isEmpty: Boolean get() = firstMicros == null
    val durationMicros: Long get() = firstMicros?.let { endMicros - it } ?: 0
    val durationMs: Long get() = durationMicros / 1000

    fun append(batch: SensorBatch, limitMicros: Long) {
        val first = firstMicros ?: batch.firstSampleMicros
        val end = batch.firstSampleMicros + (batch.frames.size * 1_000_000.0 / config.sampleRateHz).roundToLong()
        require(end - first <= limitMicros + 2) { "Calibration capture duration limit reached" }
        firstMicros = first
        endMicros = end
        for (frame in batch.frames) {
            samples++
            for (channel in config.channels) {
                val input = frame.values.getValue(channel.id)
                if (input == channel.minValue || input == channel.maxValue) clipped = true
                val filter = filters.getValue(channel.id)
                val rms = filter.accept((input - channel.offset) * channel.gain).second
                if (filter.ready && samples % config.windowSamples == 0L) windows.getValue(channel.id).add(rms)
            }
        }
    }

    fun validate(minimumMs: Int, phase: String) {
        require(durationMs >= minimumMs) { "At least $minimumMs ms $phase samples required" }
        require(!clipped) { "Clipped $phase capture; reduce gain or check electrodes" }
    }

    fun clear() {
        filters = config.channels.associate { it.id to ChannelFilter(config) }
        windows.values.forEach { it.clear() }
        firstMicros = null
        endMicros = 0
        clipped = false
        samples = 0
    }
}

private fun percentile95(values: List<Double>): Double {
    require(values.isNotEmpty()) { "No complete RMS windows in the capture" }
    val sorted = values.sorted()
    return sorted[((sorted.size - 1) * .95).toInt()]
}

/** Resting-noise measurement followed by one or more reference trials. */
class MvcCalibration(
    private val config: SignalConfig,
    private val minimumDurationMs: Int = 3000,
    private val requireMeasuredRest: Boolean = false,
    private val minimumRestDurationMs: Int = 1000,
) {
    private val gate = BatchGate(config)
    private val channelIds = config.channels.map { it.id }.toSet()
    private val referenceWindows = channelIds.associateWith { mutableListOf<Double>() }
    private val trials = mutableListOf<ReferenceTrial>()
    private val rest = CalibrationCapture(config)
    private val reference = CalibrationCapture(config)
    private var restingNoiseMv: Map<String, Double>? = null
    private var referenceDurationMicros = 0L
    private var referenceStarted = false

    init {
        require(minimumDurationMs in 1..60_000 && minimumRestDurationMs in 1..60_000)
    }

    fun acceptRest(batch: SensorBatch) {
        check(!referenceStarted && restingNoiseMv == null) { "Resting noise must be measured before the reference trials" }
        appendBatch(rest, batch, 60_000_000)
    }

    fun finishRest(): Map<String, Double> {
        check(!referenceStarted && restingNoiseMv == null) { "Resting noise must be measured before the reference trials" }
        rest.validate(minimumRestDurationMs, "resting")
        val floors = rest.windows.mapValues { (_, windows) -> max(config.noiseFloor, percentile95(windows)) }
        restingNoiseMv = floors
        rest.clear()
        return floors.toMap()
    }

    fun accept(batch: SensorBatch) {
        check(rest.isEmpty && (!requireMeasuredRest || restingNoiseMv != null)) { "Finish the resting-noise measurement first" }
        appendBatch(reference, batch, 60_000_000 - referenceDurationMicros)
        referenceStarted = true
    }

    private fun appendBatch(capture: CalibrationCapture, batch: SensorBatch, limitMicros: Long) {
        try {
            val gap = gate.accept(batch)
            // A deliberate pause between captures is allowed. Gaps during a capture invalidate it.
            require(capture.isEmpty || gap == 0L) { "Calibration capture interrupted; repeat it" }
            capture.append(batch, limitMicros)
        } catch (e: IllegalArgumentException) {
            capture.clear()
            throw e
        }
    }

    fun finishReferenceTrial(channelIds: Set<String> = this.channelIds): ReferenceTrial {
        require(channelIds.isNotEmpty() && this.channelIds.containsAll(channelIds)) { "Unknown reference channel" }
        val capture = reference
        capture.validate(minimumDurationMs, "MVC")
        val trialValues = channelIds.associateWith { id ->
            val referenceMv = percentile95(capture.windows.getValue(id))
            require(referenceMv > (restingNoiseMv?.get(id) ?: config.noiseFloor)) { "MVC below noise floor for $id" }
            referenceMv
        }
        channelIds.forEach { id -> referenceWindows.getValue(id).addAll(capture.windows.getValue(id)) }
        referenceDurationMicros += capture.durationMicros
        val trial = ReferenceTrial(capture.durationMs, trialValues)
        trials.add(trial)
        reference.clear()
        return trial.copy(referenceMv = trial.referenceMv.toMap())
    }

    /** Drops the current attempt, keeping the resting measurement and accepted trials. */
    fun discardReferenceTrial() {
        reference.clear()
    }

    fun finish(profileId: String, nowMs: Long, validDays: Int = 30): Calibration {
        require(validDays in 1..365)
        check(!requireMeasuredRest || restingNoiseMv != null) { "Measured resting noise is required" }
        if (!reference.isEmpty) finishReferenceTrial()
        val mvc = referenceWindows.mapValues { (id, windows) ->
            require(windows.isNotEmpty()) { "No valid MVC trial for $id" }
            percentile95(windows)
        }
        return Calibration(
            profileId = profileId,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + validDays * 86_400_000L,
            config = config,
            mvc = mvc,
            durationMs = referenceDurationMicros / 1000,
            restingNoiseMv = restingNoiseMv?.toMap(),
            referenceTrials = trials.map { it.copy(referenceMv = it.referenceMv.toMap()) },
        )
    }
}

internal class FeatureAccumulator {
    private var count = 0
    private var normalized = 0.0
    private var peak = 0.0
    private var rms = 0.0
    private var absolute = 0.0
    private var crossings = 0
    private var slopes = 0
    private var length = 0.0
    private var previous: Double? = null
    private var previousDelta = 0.0
    fun add(processed: Double, activation: ChannelActivation, threshold: Double) {
        count++
        normalized += activation.percentMvc
        peak = max(peak, activation.percentMvc)
        rms += activation.rmsMv
        absolute += abs(processed)
        previous?.let { old ->
            val delta = processed - old
            if (old * processed < 0 && abs(delta) > threshold) crossings++
            if (delta * previousDelta < 0 && abs(delta) > threshold && abs(previousDelta) > threshold) slopes++
            length += abs(delta)
            previousDelta = delta
        }
        previous = processed
    }
    fun finish() = ChannelFeatures(normalized / count, peak, rms / count, absolute / count, crossings, slopes, length)
}

internal data class FinishedRep(val start: Long, val end: Long, val features: RepFeatures)
internal data class EngineOutput(val live: LiveValues, val completed: FinishedRep? = null, val discarded: Boolean = false)

/** One instance belongs to one workout. Memory is bounded by channels * RMS window. */
internal class CoreEngine(private val calibration: Calibration, private val exercise: Exercise) {
    private val config = calibration.config
    private val targetIds = exercise.targetChannels
    private val synergistIds = exercise.synergistChannels
    private val targetNoisePercent = meanNoisePercent(targetIds)
    private val synergistNoisePercent = meanNoisePercent(synergistIds)
    private var filters = config.channels.associate { it.id to ChannelFilter(config) }
    private var accumulators: Map<String, FeatureAccumulator>? = null
    private var start = 0L
    private var restingSince: Long? = null
    private var blocked = false
    val recording: Boolean get() = accumulators != null

    private fun meanNoisePercent(ids: List<String>): Double = ids.sumOf { id ->
        calibration.noiseFloorMv(id) / calibration.mvc.getValue(id) * 100.0
    } / ids.size

    fun gap() {
        filters = config.channels.associate { it.id to ChannelFilter(config) }
        accumulators = null
        restingSince = null
        blocked = true
    }
    fun accept(frame: SampleFrame, time: Long): EngineOutput {
        val processed = mutableMapOf<String, Double>()
        var clipped = false
        val activations = config.channels.associate { c ->
            val input = frame.values.getValue(c.id)
            clipped = clipped || input <= c.minValue || input >= c.maxValue
            val (signal, rms) = filters.getValue(c.id).accept((input - c.offset) * c.gain)
            processed[c.id] = signal
            c.id to ChannelActivation(c.muscle, rms, rms / calibration.mvc.getValue(c.id) * 100)
        }
        val target = targetIds.sumOf { activations.getValue(it).percentMvc } / targetIds.size
        val synergist = synergistIds.sumOf { activations.getValue(it).percentMvc } / synergistIds.size
        val quality = when {
            clipped -> Quality.CLIPPED
            filters.values.any { !it.ready } -> Quality.WARMING_UP
            else -> Quality.READY
        }
        val ready = quality == Quality.READY
        val live = LiveValues(
            time, activations,
            if (ready && synergist > synergistNoisePercent) target / synergist else null,
            if (ready && target + synergist > targetNoisePercent + synergistNoisePercent) {
                target / (target + synergist) * 100
            } else null,
            quality, ready && target > exercise.overloadPercent,
        )
        if (quality != Quality.READY) {
            val discarded = accumulators != null
            accumulators = null
            restingSince = null
            if (quality == Quality.CLIPPED) blocked = true
            return EngineOutput(live, discarded = discarded)
        }
        if (blocked) {
            if (target <= exercise.endPercent) {
                if (restingSince == null) restingSince = time
                if (time - restingSince!! >= exercise.restMs * 1000L) {
                    blocked = false
                    restingSince = null
                }
            } else restingSince = null
            return EngineOutput(live)
        }
        if (accumulators == null && target >= exercise.startPercent) {
            accumulators = config.channels.associate { it.id to FeatureAccumulator() }
            start = time
            restingSince = null
        }
        val active = accumulators ?: return EngineOutput(live)
        for ((id, accumulator) in active) accumulator.add(processed.getValue(id), activations.getValue(id), config.noiseFloor)
        if (time - start > exercise.maximumRepMs * 1000L) {
            accumulators = null
            restingSince = null
            blocked = true
            return EngineOutput(live, discarded = true)
        }
        if (target <= exercise.endPercent) {
            if (restingSince == null) restingSince = time
            if (time - restingSince!! >= exercise.restMs * 1000L) {
                // The debounce/rest interval is part of this feature window and its duration.
                val end = time
                val duration = (end - start) / 1000
                val contractionDuration = (restingSince!! - start) / 1000
                accumulators = null
                restingSince = null
                if (contractionDuration < exercise.minimumRepMs) return EngineOutput(live, discarded = true)
                val features = active.mapValues { it.value.finish() }
                val meanTarget = targetIds.sumOf { features.getValue(it).meanPercentMvc } / targetIds.size
                val meanSynergist = synergistIds.sumOf { features.getValue(it).meanPercentMvc } / synergistIds.size
                return EngineOutput(live, FinishedRep(start, end,
                    RepFeatures(exerciseId = exercise.id, durationMs = duration, channels = features,
                        targetToSynergistRatio = if (meanSynergist > synergistNoisePercent) meanTarget / meanSynergist else null)))
            }
        } else restingSince = null
        return EngineOutput(live)
    }
}
