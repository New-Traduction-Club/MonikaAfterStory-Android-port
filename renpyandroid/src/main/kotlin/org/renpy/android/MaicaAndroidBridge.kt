package org.renpy.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object MaicaAndroidBridge {

    private const val TAG = "MaicaAndroidBridge"
    const val REQUEST_CODE_PICK_IMAGE = 1002
    const val MIN_COMPATIBLE_BUILD_TIMESTAMP = 1763049600L

    private const val PICKED_IMAGES_DIR = "maica_selected_images"
    private const val MAX_CACHED_PICKED_IMAGES = 10
    private val DIRECT_SUPPORTED_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

    private val requestCounter = AtomicInteger(0)
    private val lock = Any()

    @Volatile
    private var activeRequestId: Int = 0

    @Volatile
    private var completedRequestId: Int = 0

    @Volatile
    private var pickedImagePath: String? = null

    @JvmStatic
    fun openImagePicker(activity: Activity?): Int {
        val requestId = requestCounter.incrementAndGet()
        synchronized(lock) {
            activeRequestId = requestId
            pickedImagePath = null
        }

        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            markPickCompleted(requestId, null)
            return requestId
        }

        activity.runOnUiThread {
            try {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                if (intent.resolveActivity(activity.packageManager) != null) {
                    @Suppress("DEPRECATION")
                    activity.startActivityForResult(intent, REQUEST_CODE_PICK_IMAGE)
                } else {
                    val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                    }
                    @Suppress("DEPRECATION")
                    activity.startActivityForResult(
                        Intent.createChooser(fallback, null),
                        REQUEST_CODE_PICK_IMAGE
                    )
                }
            } catch (e: Exception) {
                runCatching { Log.e(TAG, "failed to launch image picker", e) }
                markPickCompleted(requestId, null)
            }
        }
        return requestId
    }

    @JvmStatic
    fun handleImagePickResult(context: Context, resultCode: Int, data: Intent?) {
        val requestId = synchronized(lock) { activeRequestId }
        if (requestId == 0) return

        val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
        if (uri == null) {
            markPickCompleted(requestId, null)
            return
        }

        val appContext = context.applicationContext
        Thread({
            val copiedPath = copyPickedImageToCache(appContext, uri, requestId)
            markPickCompleted(requestId, copiedPath)
        }, "MaicaImageCopy-$requestId").start()
    }

    @JvmStatic
    fun isImagePickDone(requestId: Int): Boolean {
        if (requestId <= 0) return true
        synchronized(lock) {
            if (requestId < activeRequestId) return true
            return completedRequestId >= requestId
        }
    }

    @JvmStatic
    fun getPickedImagePath(requestId: Int): String {
        synchronized(lock) {
            if (requestId != completedRequestId) return ""
            return pickedImagePath.orEmpty()
        }
    }

    private fun markPickCompleted(requestId: Int, path: String?) {
        synchronized(lock) {
            if (requestId < activeRequestId) return
            pickedImagePath = path
            completedRequestId = requestId
        }
    }

    private fun copyPickedImageToCache(context: Context, uri: Uri, requestId: Int): String? {
        return try {
            val dir = File(context.cacheDir, PICKED_IMAGES_DIR).apply { mkdirs() }
            pruneOldPickedImages(dir)

            val rawExt = resolveExtension(context, uri)
            val timestamp = System.currentTimeMillis()

            if (rawExt !in DIRECT_SUPPORTED_EXTENSIONS) {
                val converted = transcodeUriToJpeg(context, uri, dir, "img_${timestamp}_${requestId}.jpg")
                if (converted != null) {
                    return converted.absolutePath
                }
            }

            val ext = if (rawExt in DIRECT_SUPPORTED_EXTENSIONS) rawExt else "jpg"
            val destFile = File(dir, "img_${timestamp}_${requestId}.$ext")
            val tempFile = File(dir, "${destFile.name}.tmp")

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                    }
                }
            } ?: return null

            if (!tempFile.exists() || tempFile.length() <= 0L) {
                tempFile.delete()
                return null
            }
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
            destFile.absolutePath
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "failed to copy picked image uri", e) }
            null
        }
    }

    private fun transcodeUriToJpeg(context: Context, uri: Uri, dir: File, fileName: String): File? {
        var bitmap: Bitmap? = null
        return try {
            bitmap = context.contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input)
            } ?: return null

            val destFile = File(dir, fileName)
            val tempFile = File(dir, "$fileName.tmp")
            FileOutputStream(tempFile).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                    tempFile.delete()
                    return null
                }
            }
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
            destFile
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "failed to transcode picked image to jpeg", e) }
            null
        } finally {
            bitmap?.recycle()
        }
    }

    private fun resolveExtension(context: Context, uri: Uri): String {
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (!mime.isNullOrBlank()) {
            val fromMime = when (mime.lowercase(Locale.ROOT)) {
                "image/jpeg", "image/jpg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "image/bmp", "image/x-ms-bmp" -> "bmp"
                "image/heic" -> "heic"
                "image/heif" -> "heif"
                else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.lowercase(Locale.ROOT)
            }
            if (!fromMime.isNullOrBlank()) return fromMime
        }

        val displayName = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getString(idx) else null
                } else null
            }
        }.getOrNull()

        val nameExt = displayName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        if (!nameExt.isNullOrBlank()) return nameExt

        return uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
    }

    private fun pruneOldPickedImages(dir: File) {
        val files = dir.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") } ?: return
        if (files.size <= MAX_CACHED_PICKED_IMAGES) return
        files.sortedByDescending { it.lastModified() }
            .drop(MAX_CACHED_PICKED_IMAGES)
            .forEach { it.delete() }
    }

    @JvmStatic
    fun generateThumbnail(
        sourcePath: String?,
        outputPath: String?,
        maxWidth: Int,
        maxHeight: Int
    ): Boolean {
        if (sourcePath.isNullOrBlank() || outputPath.isNullOrBlank()) return false
        if (maxWidth <= 0 || maxHeight <= 0) return false

        val srcFile = File(sourcePath)
        if (!srcFile.exists() || !srcFile.isFile) return false

        val outFile = File(outputPath)
        val tempFile = File(outFile.parentFile ?: srcFile.parentFile, "${outFile.name}.tmp")

        var decoded: Bitmap? = null
        var oriented: Bitmap? = null
        var scaled: Bitmap? = null

        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(srcFile.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

            val exifOrientation = readExifOrientation(srcFile.absolutePath)
            val swapsAxes = exifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                exifOrientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                exifOrientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                exifOrientation == ExifInterface.ORIENTATION_TRANSVERSE

            val effectiveMaxW = if (swapsAxes) maxHeight else maxWidth
            val effectiveMaxH = if (swapsAxes) maxWidth else maxHeight
            val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, effectiveMaxW, effectiveMaxH)

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decoded = BitmapFactory.decodeFile(srcFile.absolutePath, decodeOpts) ?: return false

            oriented = applyExifOrientation(decoded, exifOrientation)
            if (oriented !== decoded) {
                decoded.recycle()
                decoded = null
            }

            val (targetW, targetH) = calculateFitDimensions(
                oriented.width,
                oriented.height,
                maxWidth,
                maxHeight
            )
            scaled = if (oriented.width != targetW || oriented.height != targetH) {
                Bitmap.createScaledBitmap(oriented, targetW, targetH, true)
            } else {
                oriented
            }
            if (scaled !== oriented) {
                oriented.recycle()
                oriented = null
            }

            outFile.parentFile?.mkdirs()
            FileOutputStream(tempFile).use { fos ->
                if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                    tempFile.delete()
                    return false
                }
            }
            if (outFile.exists()) outFile.delete()
            if (!tempFile.renameTo(outFile)) {
                tempFile.copyTo(outFile, overwrite = true)
                tempFile.delete()
            }
            outFile.exists() && outFile.length() > 0L
        } catch (e: Throwable) {
            tempFile.delete()
            runCatching { Log.e(TAG, "failed to generate mvista thumbnail", e) }
            false
        } finally {
            scaled?.recycle()
            if (oriented != null && oriented !== scaled) oriented.recycle()
            if (decoded != null && decoded !== oriented && decoded !== scaled) decoded.recycle()
        }
    }

    internal fun calculateInSampleSize(
        rawWidth: Int,
        rawHeight: Int,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        var inSampleSize = 1
        if (rawWidth <= 0 || rawHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
        while ((rawWidth / (inSampleSize * 2)) >= reqWidth && (rawHeight / (inSampleSize * 2)) >= reqHeight) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    internal fun calculateFitDimensions(
        srcWidth: Int,
        srcHeight: Int,
        maxWidth: Int,
        maxHeight: Int
    ): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0 || maxWidth <= 0 || maxHeight <= 0) {
            return Pair(max(1, srcWidth), max(1, srcHeight))
        }
        if (srcWidth <= maxWidth && srcHeight <= maxHeight) {
            return Pair(srcWidth, srcHeight)
        }
        val scale = min(maxWidth.toDouble() / srcWidth.toDouble(), maxHeight.toDouble() / srcHeight.toDouble())
        val targetW = (srcWidth * scale).roundToInt().coerceIn(1, maxWidth)
        val targetH = (srcHeight * scale).roundToInt().coerceIn(1, maxHeight)
        return Pair(targetW, targetH)
    }

    private fun readExifOrientation(path: String): Int {
        return try {
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    fun buildBootstrapScript(installDir: File): String {
        val escapedBasePath = installDir.absolutePath
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")

        return """
            init -1000 python:
                import os
                import threading
                import time

                ANDROID_MASBASE = os.environ.get("ANDROID_MASBASE", os.environ.get("ANDROID_PRIVATE", "$escapedBasePath"))

                try:
                    if float(getattr(build, "time", 0) or 0) < $MIN_COMPATIBLE_BUILD_TIMESTAMP:
                        build.time = $MIN_COMPATIBLE_BUILD_TIMESTAMP
                except Exception:
                    pass

                class select_image(object):
                    def __init__(self):
                        self.is_selecting = True
                        self.image_path = None
                        self._request_id = 0
                        try:
                            from jnius import autoclass
                            activity_cls = autoclass(str("org.renpy.android.PythonSDLActivity"))
                            self._request_id = int(activity_cls.openImagePicker())
                            t = threading.Thread(target=self._poll_result, args=(activity_cls, self._request_id))
                            t.daemon = True
                            t.start()
                        except Exception:
                            self.is_selecting = False
                            self.image_path = None

                    def _poll_result(self, activity_cls, request_id):
                        deadline = time.time() + 300.0
                        try:
                            while time.time() < deadline:
                                if activity_cls.isImagePickDone(request_id):
                                    picked = activity_cls.getPickedImagePath(request_id)
                                    self.image_path = picked if picked else None
                                    break
                                time.sleep(0.1)
                        except Exception:
                            self.image_path = None
                        finally:
                            self.is_selecting = False
                            try:
                                renpy.restart_interaction()
                                time.sleep(0.25)
                                renpy.restart_interaction()
                            except Exception:
                                pass

            init 10 python:
                def _masl_patch_maica_vista_thumbnails():
                    if not renpy.android:
                        return
                    try:
                        import os
                        import maica_vista_files_manager
                        from jnius import autoclass
                        bridge_cls = autoclass(str("org.renpy.android.MaicaAndroidBridge"))
                    except Exception:
                        return

                    cls = maica_vista_files_manager.MAICAVistaFilesManager
                    if getattr(cls, "_masl_native_thumb_patched", False):
                        return

                    orig_generate = cls._generate_thumbnail

                    def _to_jni_str(p):
                        try:
                            if isinstance(p, unicode):
                                return p.encode("utf-8")
                        except NameError:
                            pass
                        return p

                    def _masl_generate_thumbnail(self, source_path, identifier):
                        if self.magick_path and os.path.exists(self.magick_path):
                            return orig_generate(self, source_path, identifier)
                        if not self.cache_path or not source_path or not os.path.exists(source_path):
                            return None

                        output_path = self._thumbnail_output_path(identifier)
                        if not output_path:
                            return None
                        self._remove_generated_file(output_path)

                        try:
                            ok = bridge_cls.generateThumbnail(
                                _to_jni_str(source_path),
                                _to_jni_str(output_path),
                                int(self.THUMBNAIL_MAX_WIDTH),
                                int(self.THUMBNAIL_MAX_HEIGHT),
                            )
                            if not ok:
                                self._remove_generated_file(output_path)
                                return None

                            dimensions = self._probe_image_size(output_path)
                            if dimensions is None or not self._thumbnail_dimensions_are_safe(*dimensions):
                                self._remove_generated_file(output_path)
                                return None

                            return (output_path, dimensions[0], dimensions[1])
                        except Exception:
                            self._remove_generated_file(output_path)
                            return None

                    cls._generate_thumbnail = _masl_generate_thumbnail
                    cls._masl_native_thumb_patched = True

                _masl_patch_maica_vista_thumbnails()
                del _masl_patch_maica_vista_thumbnails
        """.trimIndent() + "\n"
    }
}
