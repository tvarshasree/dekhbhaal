package com.dekhbhaal.app.core

import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

/**
 * Applies the per-app language through AppCompat so it works on every supported Android
 * version (system per-app language on 13+, AppCompat backport with autoStoreLocales below).
 */
object LocaleManager {

    /** Applies [language] immediately. No-op when it is already active (avoids a recreate loop). */
    fun apply(language: AppLanguage) {
        val target = LocaleListCompat.forLanguageTags(language.tag)
        if (AppCompatDelegate.getApplicationLocales().toLanguageTags() != target.toLanguageTags()) {
            AppCompatDelegate.setApplicationLocales(target)
        }
    }

    /** The language currently applied to the app, if one was chosen. */
    fun current(): AppLanguage? = AppLanguage.fromTag(AppCompatDelegate.getApplicationLocales()[0]?.language)
}
