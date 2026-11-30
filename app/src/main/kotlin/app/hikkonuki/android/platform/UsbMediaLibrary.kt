package app.hikkonuki.android.platform

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.exifinterface.media.ExifInterface
import app.hikkonuki.android.BuildConfig
import app.hikkonuki.android.core.CaptureDateResolver
import app.hikkonuki.android.core.DeviceName
import app.hikkonuki.android.core.MediaKind
import app.hikkonuki.android.ui.LibrarySnapshot
import app.hikkonuki.android.ui.MediaDetails
import app.hikkonuki.android.ui.MediaItem
import app.hikkonuki.android.ui.MediaLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone

/**
 * Finds photos and videos on a camera attached as USB mass storage.
 *
 * Android keeps the read grants for folders selected in the system picker. The app
 * remembers which of those folders was last selected for each USB camera model.
 *
 * Listing reads only directory entries. Dates shown in the list come from the file name
 * (both cameras put the capture time there); anything that needs the file opened is left
 * to [details].
 */
class UsbMediaLibrary(private val context: Context, private val source: AndroidSource) : MediaLibrary {
    private val resolver get() = context.contentResolver
    private val folders = context.getSharedPreferences("camera_folders", Context.MODE_PRIVATE)

    private fun usbDevices() = context.getSystemService(UsbManager::class.java)?.deviceList?.values.orEmpty()

    private fun camera(devices: Collection<UsbDevice>): UsbDevice? = devices.singleOrNull { device ->
        device.deviceClass == UsbConstants.USB_CLASS_MASS_STORAGE ||
            (0 until device.interfaceCount).any { device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE }
    }

    private fun UsbDevice.modelKey() = "$vendorId:$productId"

    private fun mountedVolumes() = context.getSystemService(StorageManager::class.java)?.storageVolumes.orEmpty()
        .filter { it.isRemovable && (it.state == Environment.MEDIA_MOUNTED || it.state == Environment.MEDIA_MOUNTED_READ_ONLY) }

    private fun Uri.externalStorageId(): String? =
        takeIf { it.authority == EXTERNAL_STORAGE_AUTHORITY }?.let(DocumentsContract::getTreeDocumentId)

    private fun savedFolder(camera: UsbDevice?): Uri? =
        camera?.let { folders.getString(it.modelKey(), null) }?.let(Uri::parse)

    private fun grantedTrees(): List<Uri> = resolver.persistedUriPermissions
        .filter { it.isReadPermission && runCatching { DocumentsContract.isTreeUri(it.uri) }.getOrDefault(false) }
        .sortedByDescending { it.persistedTime }
        .map { it.uri }

    private fun treeReadable(tree: Uri): Boolean = runCatching {
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        resolver.query(root, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
    }.getOrDefault(false)

    override suspend fun isConnected(): Boolean = withContext(Dispatchers.IO) {
        usbDevices().isNotEmpty() || mountedVolumes().isNotEmpty() || inboxFiles().isNotEmpty() || grantedTrees().any(::treeReadable)
    }

    override suspend fun load(): LibrarySnapshot = withContext(Dispatchers.IO) {
        val devices = usbDevices()
        val camera = camera(devices)
        val volumes = mountedVolumes()
        val volumeIds = volumes.mapNotNull { it.uuid }
        val trees = grantedTrees()
        val saved = savedFolder(camera)
        val candidates = if (saved != null) {
            trees.filter { it == saved }
        } else if (camera == null) {
            trees
        } else {
            // Older installs only stored SAF grants. Reuse the latest readable grant for
            // a mounted card without borrowing a folder already assigned to another model.
            val assigned = folders.all.values.toSet()
            trees.filter { tree ->
                val volumeId = tree.externalStorageId()?.substringBefore(':')
                tree.toString() !in assigned && volumeIds.any { it.equals(volumeId, ignoreCase = true) }
            }
        }
        val tree = candidates.firstOrNull(::treeReadable)
        val inbox = inboxFiles()
        val connected = devices.isNotEmpty() || volumes.isNotEmpty() || tree != null || inbox.isNotEmpty()
        val zone = ZoneId.systemDefault()
        val items = LinkedHashMap<String, MediaItem>()
        if (tree != null) {
            runCatching { scanTree(tree, DocumentsContract.getTreeDocumentId(tree), 0, zone, items) }
        }
        inbox.forEach { file -> fileItem(file, "USB (inbox)", zone)?.let { items.putIfAbsent(it.id, it) } }
        // The same file can be reported by more than one route; name + size identifies it.
        val seen = HashSet<String>()
        val unique = items.values.filter { seen.add(it.toRequest().fileKey) }
        LibrarySnapshot(
            connected = connected,
            items = unique.sortedWith(compareByDescending<MediaItem> { it.dateTakenMillis ?: 0L }.thenBy { it.displayName }),
            watchedFolders = candidates.map(Uri::toString),
            deviceName = deviceName(camera ?: devices.firstOrNull()) ?: volumes.firstOrNull()?.let {
                runCatching { it.getDescription(context) }.getOrNull()?.takeIf(String::isNotBlank)
            },
            hasSavedFolder = saved != null || tree != null,
            waitingForStorage = camera != null && candidates.isNotEmpty() && tree == null,
        )
    }

    /**
     * The attached camera's own name: the USB product string of the device that offers
     * mass storage, or failing that the label Android shows for the mounted volume.
     */
    private fun deviceName(device: UsbDevice?): String? =
        device?.let { runCatching { DeviceName.of(it.manufacturerName, it.productName) }.getOrNull() }

    private fun kindOf(name: String): MediaKind? {
        // "._" files are macOS resource forks; LRV are the cameras' low-resolution proxies.
        if (name.startsWith(".") || name.startsWith("LRV_", ignoreCase = true)) return null
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "mov" -> MediaKind.VIDEO
            "jpg", "jpeg", "png", "heic", "dng" -> MediaKind.PHOTO
            else -> null
        }
    }

    private fun dateOf(name: String, lastModified: Long, zone: ZoneId): Long? =
        CaptureDateResolver.fromFileName(name, zone) ?: lastModified.takeIf { it > 0 }

    private fun scanTree(tree: Uri, documentId: String, depth: Int, zone: ZoneId, out: MutableMap<String, MediaItem>) {
        if (depth > MAX_DEPTH) return
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val folders = ArrayList<String>()
        resolver.query(children, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2).orEmpty()
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (!name.startsWith(".")) folders += id
                    continue
                }
                val kind = kindOf(name) ?: continue
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                out[uri.toString()] = MediaItem(
                    id = uri.toString(), uri = uri, displayName = name, kind = kind,
                    sizeBytes = cursor.getLong(3),
                    dateTakenMillis = dateOf(name, cursor.getLong(4), zone),
                    mimeType = MediaStoreGallery.mimeOf(name, kind),
                    sourceLabel = "USB",
                )
            }
        }
        folders.forEach { scanTree(tree, it, depth + 1, zone, out) }
    }

    private fun fileItem(file: File, label: String, zone: ZoneId): MediaItem? {
        val kind = kindOf(file.name) ?: return null
        return MediaItem(
            id = file.absolutePath, uri = Uri.fromFile(file), displayName = file.name, kind = kind,
            sizeBytes = file.length(), dateTakenMillis = dateOf(file.name, file.lastModified(), zone),
            mimeType = MediaStoreGallery.mimeOf(file.name, kind), sourceLabel = label,
        )
    }

    /**
     * Debug builds treat files pushed to the app's `usb_inbox` folder as a connected camera,
     * so the whole flow can be exercised on an emulator:
     * `adb push clip.mp4 /sdcard/Android/data/<package>/files/usb_inbox/`
     */
    private fun inboxFiles(): List<File> {
        if (!BuildConfig.DEBUG) return emptyList()
        val dir = File(context.getExternalFilesDir(null) ?: return emptyList(), "usb_inbox")
        return dir.listFiles { file -> file.isFile && kindOf(file.name) != null }?.toList().orEmpty()
    }

    override suspend fun details(item: MediaItem): MediaDetails? = withContext(Dispatchers.IO) {
        runCatching {
            if (item.kind == MediaKind.VIDEO) {
                val retriever = MediaMetadataRetriever()
                try {
                    source.setDataSource(retriever, item.id)
                    fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0L
                    var width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
                    var height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
                    if (number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 == 90L) width = height.also { height = width }
                    MediaDetails(width, height, number(MediaMetadataRetriever.METADATA_KEY_DURATION).takeIf { it > 0 }, null)
                } finally {
                    retriever.release()
                }
            } else {
                source.open(item.id).use { input ->
                    val exif = ExifInterface(input)
                    var width = exif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0).takeIf { it > 0 }
                        ?: exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                    var height = exif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0).takeIf { it > 0 }
                        ?: exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                    if (exif.rotationDegrees % 180 == 90) width = height.also { height = width }
                    val raw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                    // EXIF has no zone: it is the camera's wall clock, read here in the phone's zone.
                    val date = raw?.let {
                        runCatching {
                            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getDefault() }.parse(it)?.time
                        }.getOrNull()
                    }
                    MediaDetails(width, height, null, date)
                }
            }
        }.getOrNull()
    }

    override suspend fun exists(item: MediaItem): Boolean = withContext(Dispatchers.IO) { source.exists(item.id) }

    /**
     * Open the picker at the saved folder, or at DCIM for a camera new to the app.
     */
    override fun folderPickerIntent(): Intent {
        val saved = savedFolder(camera(usbDevices()))
        val documentId = saved?.externalStorageId()
        val volumes = mountedVolumes().filter { it.uuid != null }
        val volume = volumes.firstOrNull { it.uuid.equals(documentId?.substringBefore(':'), ignoreCase = true) }
            ?: volumes.firstOrNull()
        val intent = volume?.let { runCatching { it.createOpenDocumentTreeIntent() }.getOrNull() } ?: Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        val initialUri = when {
            saved != null && (documentId == null || volume == null) ->
                DocumentsContract.buildDocumentUri(saved.authority, DocumentsContract.getTreeDocumentId(saved))
            volume != null -> {
                val path = documentId?.substringAfter(':', "DCIM") ?: "DCIM"
                DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "${volume.uuid}:$path")
            }
            else -> null
        }
        return intent.apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            initialUri?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
        }
    }

    override fun rememberFolder(uri: Uri): Boolean = runCatching {
        check(DocumentsContract.isTreeUri(uri))
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        camera(usbDevices())?.let { folders.edit().putString(it.modelKey(), uri.toString()).apply() }
    }.isSuccess

    private companion object {
        const val MAX_DEPTH = 4
        const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    }
}
