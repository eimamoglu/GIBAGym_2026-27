package at.gibagym.core

import java.util.UUID
import kotlin.math.abs

fun newId(): String = UUID.randomUUID().toString()
fun finite(value: Double) = value.isFinite()
fun identifier(value: String) = value.matches(Regex("[a-zA-Z0-9_-]{1,64}"))

enum class SignalMode { BIPOLAR, ENVELOPE }
enum class SessionStatus { RECORDING, COMPLETED, INTERRUPTED }
enum class MeasurementSource { LIVE, REPLAY, SIMULATION, UNSPECIFIED }
enum class Quality { WARMING_UP, READY, SIGNAL_GAP, CLIPPED }
enum class EvaluationStatus { PENDING, UNAVAILABLE, CLASSIFIED, FAILED }

data class ChannelConfig(
    val id: String,
    val muscle: String,
    val offset: Double = 0.0,
    val gain: Double = 1.0,
    val minValue: Double = -10.0,
    val maxValue: Double = 10.0,
) {
    init {
        require(identifier(id) && muscle.isNotBlank() && muscle.length <= 80)
        require(listOf(offset, gain, minValue, maxValue).all(::finite))
        require(gain in 1e-9..1e6 && abs(offset) <= 1e6 && minValue < maxValue)
        require(abs(minValue) <= 1e6 && abs(maxValue) <= 1e6)
    }
}

data class SignalConfig(
    val sampleRateHz: Int,
    val channels: List<ChannelConfig>,
    val mode: SignalMode = SignalMode.ENVELOPE,
    val rmsWindowMs: Int = 50,
    val highPassHz: Double = 20.0,
    val noiseFloor: Double = 0.001,
) {
    init {
        require(sampleRateHz in 20..10000 && channels.size in 2..16)
        require(channels.map { it.id }.distinct().size == channels.size)
        require(rmsWindowMs in 10..100 && windowSamples >= 2)
        require(highPassHz.isFinite() && highPassHz > 0)
        require(mode != SignalMode.BIPOLAR || highPassHz < sampleRateHz / 2.0)
        require(noiseFloor.isFinite() && noiseFloor in 1e-9..1e3)
    }
    val windowSamples: Int get() = (sampleRateHz * rmsWindowMs / 1000).coerceAtLeast(1)
}

data class Exercise(
    val id: String,
    val name: String,
    val targetChannel: String,
    val synergistChannels: List<String>,
    val startPercent: Double = 20.0,
    val endPercent: Double = 10.0,
    val minimumRepMs: Int = 300,
    val maximumRepMs: Int = 10000,
    val restMs: Int = 200,
    val overloadPercent: Double = 100.0,
    val additionalTargetChannels: List<String>? = null,
) {
    init {
        require(identifier(id) && name.isNotBlank() && name.length <= 100)
        require(targetChannels.all(::identifier) && targetChannels.distinct().size == targetChannels.size)
        require(synergistChannels.isNotEmpty() && synergistChannels.all(::identifier))
        require(targetChannels.none { it in synergistChannels })
        require(synergistChannels.distinct().size == synergistChannels.size)
        require(startPercent.isFinite() && endPercent.isFinite() && startPercent > endPercent && endPercent >= 0)
        require(minimumRepMs in 50..60000 && maximumRepMs > minimumRepMs && maximumRepMs <= 120000)
        require(restMs in 10..5000 && overloadPercent.isFinite() && overloadPercent > 0)
    }
    val targetChannels: List<String> get() = listOf(targetChannel) + additionalTargetChannels.orEmpty()

    fun validate(config: SignalConfig) {
        val ids = config.channels.map { it.id }.toSet()
        require(targetChannels.all { it in ids } && synergistChannels.all { it in ids })
    }
}

/** Authenticated, decoded, aligned channel samples from the transport owner. Units are mV. */
data class SampleFrame(val values: Map<String, Double>)
data class SensorBatch(
    val streamId: String,
    val sequence: Long,
    val firstSampleMicros: Long,
    val sampleRateHz: Int,
    val frames: List<SampleFrame>,
)

data class ReferenceTrial(val durationMs: Long, val referenceMv: Map<String, Double>)

data class Calibration(
    val id: String = newId(),
    val profileId: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val config: SignalConfig,
    val mvc: Map<String, Double>,
    val durationMs: Long,
    // Missing in older records. Their configured lower bound remains the fallback.
    val restingNoiseMv: Map<String, Double>? = null,
    val referenceTrials: List<ReferenceTrial>? = null,
) {
    val hasMeasuredRest: Boolean get() = restingNoiseMv?.let { noise ->
        noise.keys == config.channels.map { it.id }.toSet() && noise.all { (id, floor) ->
            floor.isFinite() && floor >= config.noiseFloor && mvc[id]?.let { floor < it } == true
        }
    } == true

    fun noiseFloorMv(channelId: String): Double = restingNoiseMv?.get(channelId)
        ?.takeIf { it.isFinite() && it >= config.noiseFloor } ?: config.noiseFloor
}
data class Consent(val version: String, val acceptedAtMs: Long, val trainingData: Boolean, val rawData: Boolean)
data class Profile(val id: String = newId(), val pseudonym: String, val createdAtMs: Long, val consent: Consent)
data class RetentionPolicy(val sessionDays: Int = 90, val rawDays: Int = 7) {
    init { require(sessionDays in 1..3650 && rawDays in 1..sessionDays) }
}
data class WorkoutSession(
    val id: String = newId(), val profileId: String, val exercise: Exercise,
    val calibration: Calibration, val startedAtMs: Long, val endedAtMs: Long? = null,
    val status: SessionStatus = SessionStatus.RECORDING, val retainRaw: Boolean = false,
    val repetitions: Int = 0, val droppedBatches: Long = 0,
    val source: MeasurementSource? = null,
)
data class ChannelActivation(val muscle: String, val rmsMv: Double, val percentMvc: Double)
data class LiveValues(
    val sampleMicros: Long, val channels: Map<String, ChannelActivation>,
    val targetToSynergistRatio: Double?, val targetSharePercent: Double?,
    val quality: Quality, val overload: Boolean,
)
data class ChannelFeatures(
    val meanPercentMvc: Double, val peakPercentMvc: Double, val meanRmsMv: Double,
    val meanAbsoluteMv: Double, val zeroCrossings: Int, val slopeSignChanges: Int,
    val waveformLengthMv: Double,
)
data class RepFeatures(
    val schemaVersion: Int = 1, val exerciseId: String, val durationMs: Long,
    val channels: Map<String, ChannelFeatures>, val targetToSynergistRatio: Double?,
)
data class Prediction(
    val status: EvaluationStatus, val modelVersion: String? = null,
    val label: String? = null, val confidence: Double? = null,
)
data class ReferenceLabel(val label: String, val source: String, val labeledAtMs: Long)
data class Repetition(
    val id: String = newId(), val sessionId: String, val number: Int,
    val startedMicros: Long, val endedMicros: Long, val features: RepFeatures,
    val prediction: Prediction,
    val referenceLabel: ReferenceLabel? = null,
)
data class RawChunk(val repetitionId: String, val frames: List<SensorBatch>)
data class ProfileExport(
    val schemaVersion: Int = 1, val exportedAtMs: Long, val profile: Profile,
    val calibrations: List<Calibration>, val sessions: List<WorkoutSession>,
    val repetitions: List<Repetition>, val raw: List<RawChunk>,
)

/** Implementations must run offline and declare exactly which feature schema they accept. */
interface RepClassifier {
    val featureSchemaVersion: Int
    val modelVersion: String
    suspend fun classify(features: RepFeatures): Prediction
}
object NoClassifier : RepClassifier {
    override val featureSchemaVersion = 1
    override val modelVersion = "unavailable"
    override suspend fun classify(features: RepFeatures) = Prediction(EvaluationStatus.UNAVAILABLE)
}

interface TrainingRepository : AutoCloseable {
    fun createProfile(profile: Profile)
    fun profile(id: String): Profile?
    fun profiles(): List<Profile>
    /** Revoking raw-data consent also removes existing raw data in the same transaction. */
    fun updateConsent(id: String, consent: Consent)
    fun saveCalibration(calibration: Calibration)
    fun calibrations(profileId: String): List<Calibration>
    fun createSession(session: WorkoutSession)
    fun session(id: String): WorkoutSession?
    fun sessions(profileId: String): List<WorkoutSession>
    fun saveRepetition(session: WorkoutSession, repetition: Repetition, raw: RawChunk?)
    fun updatePrediction(repetitionId: String, prediction: Prediction)
    fun labelRepetition(profileId: String, repetitionId: String, label: ReferenceLabel)
    fun updateSession(session: WorkoutSession)
    fun repetitions(sessionId: String): List<Repetition>
    fun deleteSession(profileId: String, sessionId: String)
    fun deleteProfile(id: String)
    fun clearRaw(profileId: String)
    fun applyRetention(nowMs: Long, policy: RetentionPolicy)
    fun recoverInterrupted(nowMs: Long)
    fun exportProfile(profileId: String, nowMs: Long, includeRaw: Boolean = false): ProfileExport
}
