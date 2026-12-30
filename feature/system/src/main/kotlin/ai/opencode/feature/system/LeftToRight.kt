package ai.opencode.feature.system

import ai.opencode.core.R as CoreR
import android.content.Context
import android.content.res.Configuration
import android.text.TextUtils
import android.view.View
import java.util.Locale

/**
 * Keeps an activity's configuration left-to-right when its resolved strings are LTR (for example
 * under an untranslated RTL system locale). Returns null when the resolved locale is RTL or when
 * Developer Options forces RTL (which [TextUtils.getLayoutDirectionFromLocale] checks itself), so
 * Android mirrors the window and its Compose popups and dialogs natively.
 */
object LeftToRight {
    fun configuration(base: Context): Configuration? {
        val locale = Locale.forLanguageTag(base.getString(CoreR.string.core_language_tag))
        if (TextUtils.getLayoutDirectionFromLocale(locale) == View.LAYOUT_DIRECTION_RTL) return null
        return Configuration().apply { setLayoutDirection(Locale.ENGLISH) }
    }
}
