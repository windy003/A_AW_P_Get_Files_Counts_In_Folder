package com.dirhttp.app.files

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.dirhttp.app.data.SharedRoot

data class CountResult(
    val count: Int,
    val error: String? = null
)

/**
 * Counts files directly inside a selected SAF tree. Subdirectories are not entered and file
 * names are never returned or exposed.
 */
object DirectoryCounter {

    private const val TAG = "DirectoryCounter"

    fun count(context: Context, root: SharedRoot): CountResult {
        val tree = DocumentFile.fromTreeUri(context, root.uri)
            ?: return CountResult(0, "无法打开目录，请重新添加")
        if (!tree.isDirectory) return CountResult(0, "所选项目不是目录")

        val children = try {
            tree.listFiles()
        } catch (e: Exception) {
            Log.w(TAG, "Could not list ${tree.uri}", e)
            return CountResult(0, "无法读取目录内容")
        }

        var count = 0
        var failedItems = 0
        for (child in children) {
            try {
                if (!child.isDirectory) count++
            } catch (e: Exception) {
                Log.w(TAG, "Could not inspect an item in ${root.uri}", e)
                failedItems++
            }
        }

        val error = if (failedItems > 0) {
            "部分文件无法读取（$failedItems 个错误）"
        } else {
            null
        }
        return CountResult(count, error)
    }
}
