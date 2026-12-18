package com.dekhbhaal.app.core

/**
 * What this installation does. Chosen once during setup.
 *
 * SHED: monitors charging and sends events. Must never play an alarm sound.
 * CARETAKER: receives alerts and plays the notification sound.
 */
enum class PhoneRole {
    SHED,
    CARETAKER;

    companion object {
        fun fromName(name: String?): PhoneRole? = entries.firstOrNull { it.name == name }
    }
}
