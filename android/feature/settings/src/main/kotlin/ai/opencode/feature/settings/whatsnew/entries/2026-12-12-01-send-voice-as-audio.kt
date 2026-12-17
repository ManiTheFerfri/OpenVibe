package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.smaller
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Destination
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.SettingsDestination
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.sendVoiceAsAudio: WhatsNewEntry
    get() = smaller(
        id = "send-voice-as-audio",
        day = "2026-12-12",
        title = localized(R.string.settings_sessions_send_voice_as_audio),
        symbol = "waveform",
        summary = localized(R.string.settings_sessions_audio_footer),
        tryIt = Destination.Open(SettingsDestination.Sessions),
    )
