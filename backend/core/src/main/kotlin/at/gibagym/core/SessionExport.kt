package at.gibagym.core

/** Scope the export to one workout and its own calibration, repetitions, and optional raw data. */
fun ProfileExport.forSession(sessionId: String): ProfileExport {
    val session = requireNotNull(sessions.singleOrNull { it.id == sessionId && it.profileId == profile.id }) {
        "Session does not belong to profile"
    }
    val sessionRepetitions = repetitions.filter { it.sessionId == session.id }
    val repetitionIds = sessionRepetitions.mapTo(hashSetOf()) { it.id }
    return copy(
        calibrations = listOf(session.calibration),
        sessions = listOf(session),
        repetitions = sessionRepetitions,
        raw = raw.filter { it.repetitionId in repetitionIds },
    )
}
