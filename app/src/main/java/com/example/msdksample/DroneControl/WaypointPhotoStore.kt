package com.example.msdksample

import android.content.Context
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * 待上传的航点抓拍照片。
 *
 * 抓拍时先保存点位和照片编号，上传时从 1.1 指令的 detectTimeCur 取分钟生成文件名。
 */
class WaypointPhotoStore(context: Context) {

    companion object {
        private const val TAG = "WaypointPhoto"
        private const val DIR_NAME = "waypoint_photos"

        const val PHOTOS_PER_WAYPOINT = 3
        private const val MAX_PENDING = 80 * PHOTOS_PER_WAYPOINT
        private val BURST_PHOTO = Regex("wp([1-9]\\d*)_([1-3])_\\d+\\.jpg")

        internal fun uploadFileName(localName: String, detectTimeCur: String, legacyNumber: Int): String {
            val photo = BURST_PHOTO.matchEntire(localName)
                ?: return String.format(Locale.US, "%s-pic-%04d.jpg", detectTimeCur, legacyNumber)
            val (waypoint, shot) = photo.destructured
            return "${detectTimeCur.take(12)}-${waypoint}_$shot.jpg"
        }
    }

    private val directory = File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    fun savePhoto(stopNumber: Int, photoNumber: Int, jpeg: ByteArray): File {
        trimIfNeeded()
        val temporary = File.createTempFile("wp${stopNumber}_${photoNumber}_", ".tmp", directory)
        val photo = File(directory, "${temporary.nameWithoutExtension}.jpg")
        try {
            temporary.writeBytes(jpeg)
            check(temporary.renameTo(photo)) { "无法保存 ${photo.name}" }
            return photo
        } finally {
            temporary.delete()
        }
    }

    /** 待上传照片，按拍摄时间升序（先到的点位先传） */
    fun pending(): List<File> {
        val files = directory.listFiles() ?: return emptyList()
        return files
            .filter { it.isFile && it.length() > 0L && it.name.endsWith(".jpg", ignoreCase = true) }
            .sortedBy { it.lastModified() }
    }

    fun delete(file: File) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "删除已上传照片失败: ${file.name}")
        }
    }

    fun clearPending() {
        pending().forEach { delete(it) }
    }

    private fun trimIfNeeded() {
        val files = pending()
        if (files.size < MAX_PENDING) return
        val overflow = files.size - MAX_PENDING + 1
        files.take(overflow).forEach {
            Log.w(TAG, "待上传照片超过上限，丢弃最旧的一张: ${it.name}")
            delete(it)
        }
    }
}
