package ru.gpsantiradar.app

import android.content.SharedPreferences

enum class AlertSound(val title: String) {
    VOICE("Голос"), SOUND("Звук"), SILENT("Тихо")
}

enum class AlertProfile(val sound: AlertSound?) {
    VOICE(AlertSound.VOICE), SOUND(AlertSound.SOUND), SILENT(AlertSound.SILENT), CUSTOM(null);

    val title: String get() = sound?.title ?: "Пользователь"
}

class AlertAudioSettings(private val preferences: SharedPreferences) {
    var profile: AlertProfile
        get() {
            val stored = preferences.getString(PROFILE_KEY, null)
            return AlertProfile.entries.firstOrNull { it.name == stored } ?: AlertProfile.VOICE
        }
        set(value) = preferences.edit().putString(PROFILE_KEY, value.name).apply()

    fun customSound(type: Int): AlertSound {
        val stored = preferences.getString("$TYPE_PREFIX$type", null)
        return AlertSound.entries.firstOrNull { it.name == stored } ?: AlertSound.VOICE
    }

    fun setCustomSound(type: Int, sound: AlertSound) {
        preferences.edit().putString("$TYPE_PREFIX$type", sound.name).apply()
    }

    fun soundFor(type: Int): AlertSound = profile.sound ?: customSound(type)

    companion object {
        private const val PROFILE_KEY = "alert_audio_profile"
        private const val TYPE_PREFIX = "alert_audio_type_"

        fun affectsAudio(key: String?) =
            key == null || key == PROFILE_KEY || key.startsWith(TYPE_PREFIX)
    }
}
