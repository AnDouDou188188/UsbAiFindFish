/*
 * Copyright 2017-2023 ayf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.ayf.ausbc.utils

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.ChecksSdkIntAtLeast
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer

/** Media utils
 *
 * @author Created by ayf on 2022/2/23
 */
object MediaUtils {

    private const val TAG = "MediaUtils"

    private val AUDIO_SAMPLING_RATES = intArrayOf(
        96000,  // 0
        88200,  // 1
        64000,  // 2
        48000,  // 3
        44100,  // 4
        32000,  // 5
        24000,  // 6
        22050,  // 7
        16000,  // 8
        12000,  // 9
        11025,  // 10
        8000,  // 11
        7350,  // 12
        -1,  // 13
        -1,  // 14
        -1
    )

    /**
     * 获取应用专属的 DCIM 输出目录（Android/data/<包名>/files/DCIM/Camera）。
     *
     * ★ 上架合规（Android 10+ 分区存储）：应用私有目录写入无需任何存储权限，
     *   所有拍照/录像先落到这里，再由 [exportToGallery] 导出到系统相册。
     *   目录不存在时自动创建；外部存储不可用时回退到内部 files 目录。
     *
     * @param context 任意上下文，可为空（为空时返回空字符串）
     * @return 目录绝对路径；无法获取时返回空字符串
     */
    fun getAppDcimDir(context: Context?): String {
        if (context == null) {
            return ""
        }
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DCIM)
            ?: context.filesDir
            ?: return ""
        val dir = File(base, "Camera")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir.absolutePath
    }

    /**
     * 将应用私有目录中的媒体文件导出到系统相册（MediaStore）。
     *
     * ★ 上架合规（Android 10+ 分区存储必需）：targetSdk 29+ 后禁止用 File API
     *   直写公共 DCIM 目录，必须通过 MediaStore 插入记录并写入数据流。
     *   - Android 10(Q) 及以上：insert + IS_PENDING 流程，无需存储权限；
     *   - Android 9 及以下：复制到公共 DCIM/Camera 后插入 DATA 记录（旧存储权限）。
     *   导出失败不影响本地私有文件，缩略图仍可直接读取私有路径。
     *
     * @param context 任意上下文
     * @param srcFile 已写入完成的源文件（应用私有目录）
     * @param isVideo true=视频，false=图片
     * @return 成功返回相册中的 content Uri，失败返回 null
     */
    fun exportToGallery(context: Context?, srcFile: File?, isVideo: Boolean): Uri? {
        if (context == null || srcFile == null || !srcFile.exists() || srcFile.length() <= 0L) {
            return null
        }
        val resolver = context.contentResolver
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val mimeType = if (isVideo) "video/mp4" else "image/jpeg"
        // Android 9 及以下：没有分区存储，直接复制到公共目录再插 DATA 记录
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return try {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    "Camera"
                )
                if (!dir.exists()) {
                    dir.mkdirs()
                }
                val dest = File(dir, srcFile.name)
                srcFile.copyTo(dest, overwrite = true)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DATA, dest.absolutePath)
                    put(MediaStore.MediaColumns.DISPLAY_NAME, dest.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.SIZE, dest.length())
                }
                resolver.insert(collection, values)
            } catch (e: Exception) {
                Logger.e(TAG, "exportToGallery legacy failed", e)
                null
            }
        }
        // Android 10 及以上：走 MediaStore 标准插入 + 拷贝流
        var uri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, srcFile.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Camera")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = resolver.insert(collection, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                srcFile.inputStream().use { input -> input.copyTo(out) }
            } ?: run {
                resolver.delete(uri, null, null)
                return null
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            Logger.e(TAG, "exportToGallery failed", e)
            try {
                uri?.let { resolver.delete(it, null, null) }
            } catch (_: Exception) {
            }
            return null
        }
    }

    fun readRawTextFile(context: Context, rawId: Int): String {
        val inputStream = context.resources.openRawResource(rawId)
        val br = BufferedReader(InputStreamReader(inputStream))
        var line: String?
        val sb = StringBuilder()
        try {
            while (br.readLine().also { line = it } != null) {
                sb.append(line)
                sb.append("\n")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Logger.e(TAG, "open raw file failed!", e)
        }
        try {
            br.close()
        } catch (e: IOException) {
            e.printStackTrace()
            Logger.e(TAG, "close raw file failed!", e)
        }
        return sb.toString()
    }

    /**
     * 查询媒体库中最近一条图片/视频（图片与视频合并按 DATE_ADDED 倒序取第一条）。
     *
     * ★ 分区存储适配：不再读取已废弃的 DATA 文件路径列（Android 10+ 上不可靠，
     *   且 File.exists() 对非本应用写入的文件会误判失败），直接返回 content Uri
     *   字符串，可交给 Glide 等图片加载器直接使用。
     *
     * @return 最近媒体的 content Uri 字符串；查询失败或无媒体时返回 null
     */
    fun findRecentMedia(context: Context): String? {
        return try {
            val filesUri = MediaStore.Files.getContentUri("external")
            val projection = arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.MEDIA_TYPE
            )
            val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE}=? OR " +
                "${MediaStore.Files.FileColumns.MEDIA_TYPE}=?"
            val selectionArgs = arrayOf(
                MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
            )
            val sortOrder = "${MediaStore.Files.FileColumns.DATE_ADDED} DESC, " +
                "${MediaStore.Files.FileColumns._ID} DESC"
            context.contentResolver.query(
                filesUri, projection, selection, selectionArgs, sortOrder
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    val mediaType = cursor.getInt(1)
                    // ★ 必须回填对应媒体集合的 Uri（images/video/media）：
                    //   Files 集合的 Uri（media/external/file/…）三星/华为等系统相册不注册，
                    //   点跳转会弹“打开方式”选择框甚至无人处理
                    val base = if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    } else {
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    }
                    return ContentUris.withAppendedId(base, id).toString()
                }
            }
            null
        } catch (e: Exception) {
            Logger.e(TAG, "findRecentMedia failed", e)
            null
        }
    }

    fun findRecentMedia(context: Context, isImage: Boolean): String? {
        val uri: Uri
        val sortOrder: String
        val columnName: String
        val projection = if (isImage) {
            columnName = MediaStore.Images.Media.DATA
            sortOrder = MediaStore.Images.ImageColumns._ID + " DESC"
            uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            arrayOf(
                MediaStore.Images.Media.DATA, MediaStore.Images.ImageColumns.DATE_ADDED,
                MediaStore.Images.Media.SIZE, MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT
            )
        } else {
            columnName = MediaStore.Video.Media.DATA
            sortOrder = MediaStore.Video.VideoColumns._ID + " DESC"
            uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            arrayOf(
                MediaStore.Video.Media.DATA, MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.VideoColumns.DATE_ADDED, MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.MIME_TYPE, MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT
            )
        }
        context.contentResolver.query(
            uri,
            projection,
            null,
            null,
            sortOrder
        )?.apply {
            if (count < 1) {
                close()
                return null
            }
            while (moveToNext()) {
                val data = getString(getColumnIndexOrThrow(columnName))
                val file = File(data)
                if (file.exists()) {
                    close()
                    return file.path
                }
            }
        }.also {
            it?.close()
        }
        return null
    }

    fun saveYuv2Jpeg(path: String, data: ByteArray, width: Int, height: Int): Boolean {
        val yuvImage = try {
            YuvImage(data, ImageFormat.NV21, width, height, null)
        } catch (e: Exception) {
            Logger.e(TAG, "create YuvImage failed.", e)
            null
        } ?: return false
        val bos = ByteArrayOutputStream(data.size)
        var result = try {
            yuvImage.compressToJpeg(Rect(0, 0, width, height), 100, bos)
        } catch (e: Exception) {
            Logger.e(TAG, "compressToJpeg failed.", e)
            false
        }
        if (! result) {
            return false
        }
        val buffer = bos.toByteArray()
        val file = File(path)
        val fos: FileOutputStream?
        try {
            fos = FileOutputStream(file)
            fos.write(buffer)
            fos.close()
        } catch (e: IOException) {
            Logger.e(TAG, "saveYuv2Jpeg failed.", e)
            result = false
            e.printStackTrace()
        } finally {
            try {
                bos.close()
            } catch (e: IOException) {
                result = false
                Logger.e(TAG, "saveYuv2Jpeg failed.", e)
                e.printStackTrace()
            }
        }
        return result
    }

    fun transformYuv2Jpeg(data: ByteArray, width: Int, height: Int): ByteArray? {
        val yuvImage = try {
            YuvImage(data, ImageFormat.NV21, width, height, null)
        } catch (e: Exception) {
            Logger.e(TAG, "create YuvImage failed.", e)
            null
        } ?: return null
        val bos = ByteArrayOutputStream(data.size)
        return try {
            yuvImage.compressToJpeg(Rect(0, 0, width, height), 100, bos)
            bos.toByteArray()
        } catch (e: Exception) {
            Logger.e(TAG, "compressToJpeg failed.", e)
            null
        }
    }

    fun transferByte2Short(data: ByteArray, readBytes: Int): ShortArray {
        // byte[] to short[], the length of the array is reduced by half
        val shortLen = readBytes / 2
        // Assemble byte[] numbers as ByteBuffer buffers
        val byteBuffer: ByteBuffer = ByteBuffer.wrap(data, 0, readBytes)
        // Convert ByteBuffer to little endian and get shortBuffer
        val shortBuffer: ShortBuffer = byteBuffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val shortData = ShortArray(shortLen)
        shortBuffer.get(shortData, 0, shortLen)
        return shortData
    }

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.Q)
    fun isAboveQ(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }
    fun addADTStoPacket(packet: ByteArray, packetLen: Int, sampleRate: Int) {
        val packetWithAdts = ByteArray(packetLen + 7)
        packetWithAdts[0] = 0xFF.toByte()
        packetWithAdts[1] = 0xF1.toByte()
        packetWithAdts[2] = (((2 - 1 shl 6) + (AUDIO_SAMPLING_RATES.indexOf(sampleRate) shl 2) + (1 shr 2)).toByte())
        packetWithAdts[3] = ((1 and 3 shl 6) + (packetLen shr 11)).toByte()
        packetWithAdts[4] = (packetLen and 0x7FF shr 3).toByte()
        packetWithAdts[5] = ((packetLen and 7 shl 5) + 0x1F).toByte()
        packetWithAdts[6] = 0xFC.toByte()
        System.arraycopy(packet, 0, packetWithAdts, 7, packetLen)
    }

}
