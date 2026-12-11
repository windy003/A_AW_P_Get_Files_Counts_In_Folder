package com.dirhttp.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * A directory that the user explicitly granted access to through the system picker.
 */
data class SharedRoot(
    val id: String,
    val uri: Uri,
    val displayName: String
)

/**
 * Persists the selected SAF (Storage Access Framework) trees and their read permission.
 */
class RootStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun getAll(): List<SharedRoot> {
        val raw = prefs.getString(KEY_ROOTS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val uriString = item.optString("uri")
                    if (uriString.isBlank()) continue
                    val uri = Uri.parse(uriString)
                    val name = item.optString("name").ifBlank { fallbackName(uri) }
                    add(
                        SharedRoot(
                            id = item.optString("id").ifBlank { idFor(uri) },
                            uri = uri,
                            displayName = name
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read saved roots", e)
            emptyList()
        }
    }

    /**
     * Adds a tree URI. Returns null when the directory was already added.
     */
    @Synchronized
    fun add(uri: Uri): SharedRoot? {
        val current = getAll()
        if (current.any { it.uri == uri }) return null

        try {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            // Some document providers do not offer persistable grants. The directory can still
            // be served for the current process lifetime, so keep it and try anyway.
            Log.w(TAG, "Provider did not grant a persistable URI permission", e)
        }

        val document = DocumentFile.fromTreeUri(appContext, uri)
        val name = document?.name?.takeIf { it.isNotBlank() } ?: fallbackName(uri)
        val root = SharedRoot(
            id = idFor(uri),
            uri = uri,
            displayName = name
        )
        save(current + root)
        return root
    }

    @Synchronized
    fun remove(id: String): SharedRoot? {
        val current = getAll()
        val root = current.firstOrNull { it.id == id } ?: return null
        save(current.filterNot { it.id == id })
        try {
            appContext.contentResolver.releasePersistableUriPermission(
                root.uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not release URI permission", e)
        }
        return root
    }

    fun findById(id: String): SharedRoot? = getAll().firstOrNull { it.id == id }

    private fun save(roots: List<SharedRoot>) {
        val array = JSONArray()
        roots.forEach { root ->
            array.put(
                JSONObject()
                    .put("id", root.id)
                    .put("uri", root.uri.toString())
                    .put("name", root.displayName)
            )
        }
        prefs.edit().putString(KEY_ROOTS, array.toString()).apply()
    }

    private fun fallbackName(uri: Uri): String {
        val segment = uri.lastPathSegment ?: return "未命名目录"
        return Uri.decode(segment).substringAfterLast('/').substringAfterLast(':').ifBlank {
            "未命名目录"
        }
    }

    companion object {
        private const val TAG = "RootStore"
        private const val PREFS_NAME = "shared_roots"
        private const val KEY_ROOTS = "roots"

        fun idFor(uri: Uri): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(uri.toString().toByteArray(Charsets.UTF_8))
            return buildString {
                for (i in 0 until 6) {
                    append((digest[i].toInt() and 0xff).toString(16).padStart(2, '0'))
                }
            }
        }
    }
}
