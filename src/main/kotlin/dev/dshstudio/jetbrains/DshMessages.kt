package dev.dshstudio.jetbrains

import dev.dshstudio.jetbrains.settings.DshSettings
import java.text.MessageFormat
import java.util.Locale
import java.util.MissingResourceException
import java.util.ResourceBundle

/** Messages come from the two property bundles selected by the locale setting; `auto` follows the IDE default. */
object DshMessages {
    private const val BUNDLE = "messages.DshBundle"

    fun locale(): Locale = when (DshSettings.getInstance().locale) {
        DshSettings.LOCALE_EN -> Locale.ENGLISH
        DshSettings.LOCALE_ZH_CN -> Locale.SIMPLIFIED_CHINESE
        else -> Locale.getDefault()
    }

    fun get(key: String): String = try {
        ResourceBundle.getBundle(BUNDLE, locale(), DshMessages::class.java.classLoader).getString(key)
    } catch (_: MissingResourceException) {
        key
    }

    fun get(key: String, vararg args: Any): String = MessageFormat.format(get(key), *args)
}
