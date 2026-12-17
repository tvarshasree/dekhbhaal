package com.dekhbhaal.app.core

/** Languages the app ships with. [tag] is the BCP-47 tag used for resources and the server. */
enum class AppLanguage(val tag: String) {
    ENGLISH("en"),
    HINDI("hi");

    companion object {
        fun fromTag(tag: String?): AppLanguage? =
            entries.firstOrNull { it.tag.equals(tag?.substringBefore('-'), ignoreCase = true) }
    }
}
