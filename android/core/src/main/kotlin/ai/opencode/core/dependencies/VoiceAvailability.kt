package ai.opencode.core.dependencies

/**
 * Runtime gate for voice/microphone features (`AND-01`).
 * Always `false` in OpenVibe live builds because embedded `opencode serve` hosts no voice endpoints.
 */
object VoiceAvailability : DependencyKey<Boolean> {
    override val liveValue: Boolean = false
    override val testValue: Boolean = true
}
