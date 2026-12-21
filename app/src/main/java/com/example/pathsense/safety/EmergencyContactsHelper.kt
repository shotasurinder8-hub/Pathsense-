package com.example.pathsense.safety

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedContact(
    val name: String,
    val phone: String
)

/**
 * Stores up to 3 user-entered quick-dial emergency contacts locally.
 * Uses ACTION_DIAL only — requires zero READ_CONTACTS or CALL_PHONE permissions.
 */
class EmergencyContactsHelper(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): List<SavedContact> {
        val raw = prefs.getString(KEY_CONTACTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val name = obj.optString("name").trim()
                    val phone = obj.optString("phone").trim()
                    if (name.isNotEmpty() && phone.isNotEmpty()) {
                        add(SavedContact(name, phone))
                    }
                }
            }.take(MAX_CONTACTS)
        }.getOrDefault(emptyList())
    }

    fun add(name: String, phone: String): List<SavedContact> {
        val cleanName = name.trim().take(24)
        val cleanPhone = phone.trim().filter { it.isDigit() || it == '+' || it == ' ' || it == '-' }.take(20)
        if (cleanName.isEmpty() || cleanPhone.isEmpty()) return load()
        val updated = (listOf(SavedContact(cleanName, cleanPhone)) + load()
            .filterNot { it.phone == cleanPhone }).take(MAX_CONTACTS)
        save(updated)
        return updated
    }

    fun remove(phone: String): List<SavedContact> {
        val updated = load().filterNot { it.phone == phone }
        save(updated)
        return updated
    }

    private fun save(list: List<SavedContact>) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(JSONObject().put("name", c.name).put("phone", c.phone))
        }
        prefs.edit().putString(KEY_CONTACTS, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "pathsense_contacts"
        private const val KEY_CONTACTS = "saved_contacts_json"
        const val MAX_CONTACTS = 3
    }
}
