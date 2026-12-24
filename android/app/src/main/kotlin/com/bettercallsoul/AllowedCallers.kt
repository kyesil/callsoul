package com.bettercallsoul

import android.content.Context
import androidx.core.content.edit

/**
 * Numbers the user said are not spam, from the number's page. Their calls always ring, as a saved
 * contact's do, whatever other people voted or a prefix or country rule says, and they show no spam
 * badge. Blocking the number again, or reporting it as spam, takes it off. Numbers match by their
 * last ten digits, so +90 850... finds 0850...
 */
class AllowedCallers(context: Context) {
    private val prefs = context.getSharedPreferences("allowed_callers", Context.MODE_PRIVATE)

    @Volatile
    private var keys: Set<String> = prefs.getStringSet(KEY, null).orEmpty().toSet()

    fun isAllowed(number: String): Boolean = keyOf(number)?.let(keys::contains) == true

    @Synchronized
    fun allow(number: String) = save(keys + listOfNotNull(keyOf(number)))

    @Synchronized
    fun remove(number: String) = save(keys - listOfNotNull(keyOf(number)).toSet())

    private fun save(new: Set<String>) {
        if (new == keys) return
        keys = new
        prefs.edit { putStringSet(KEY, new) }
    }

    companion object {
        private const val KEY = "numbers"

        internal fun keyOf(number: String): String? = number.filter(Char::isDigit).takeLast(10).takeIf { it.length >= 5 }
    }
}
