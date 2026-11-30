package app.hikkonuki.android.platform

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.StorageVolumeBuilder
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
class UsbMediaLibraryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val usb = shadowOf(context.getSystemService(UsbManager::class.java))
    private val storage = shadowOf(context.getSystemService(StorageManager::class.java))
    private val library = UsbMediaLibrary(context, AndroidSource(context))
    private val photos = mapOf(
        "1234-ABCD:DCIM/DJI" to "DJI.JPG",
        "1234-ABCD:DCIM/Camera01" to "IMG.JPG",
        "1234-ABCD:DCIM/Camera02" to "NEW.JPG",
        "1234-ABCD:DCIM/Empty" to null,
        "5678-EFAB:DCIM/Camera01" to "OTHER.JPG",
    )
    private var attached: UsbDevice? = null
    private var mountedUuid: String? = null

    @Before
    fun setUp() {
        ShadowContentResolver.registerProviderInternal(AUTHORITY, object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
                val id = DocumentsContract.getDocumentId(uri)
                return MatrixCursor(requireNotNull(projection)).apply {
                    if (mountedUuid == id.substringBefore(':') && id in photos) {
                        if (uri.lastPathSegment != "children") addRow(arrayOf(id))
                        else photos[id]?.let { addRow(arrayOf<Any>("$id/$it", it, "image/jpeg", 100L, 0L)) }
                    }
                }
            }
        })
    }

    private fun attach(product: Int, address: String) {
        attached?.let(usb::removeUsbDevice)
        val device = Shadow.newInstanceOf(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mName", address)
        ReflectionHelpers.setField(device, "mVendorId", 100)
        ReflectionHelpers.setField(device, "mProductId", product)
        ReflectionHelpers.setField(device, "mClass", UsbConstants.USB_CLASS_MASS_STORAGE)
        usb.addOrUpdateUsbDevice(device, false)
        attached = device
    }

    private fun mount(uuid: String?) {
        mountedUuid = uuid
        storage.resetStorageVolumeList()
        if (uuid == null) return
        storage.addStorageVolume(
            StorageVolumeBuilder(uuid, File("/storage/$uuid"), "USB", Process.myUserHandle(), Environment.MEDIA_MOUNTED)
                .setIsRemovable(true).setFsUuid(uuid).build(),
        )
    }

    private fun tree(id: String): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, id)

    private fun UsbMediaLibrary.pickerStart(): Uri? =
        folderPickerIntent().getParcelableExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java)

    @Test
    fun eachModelReopensItsLatestFolderEvenWithTheSameCardAndANewUsbAddress() = runTest {
        mount("1234-ABCD")
        attach(200, "first-attach")
        assertTrue(library.rememberFolder(tree("1234-ABCD:DCIM/DJI")))

        attach(201, "second-attach")
        val unknown = library.load()
        assertTrue(unknown.connected)
        assertFalse(unknown.hasSavedFolder)
        assertFalse(unknown.waitingForStorage)
        assertTrue(unknown.items.isEmpty())
        assertTrue(library.rememberFolder(tree("1234-ABCD:DCIM/Camera01")))
        assertTrue(library.rememberFolder(tree("1234-ABCD:DCIM/Camera02")))

        val reopened = UsbMediaLibrary(context, AndroidSource(context))
        attach(200, "first-reattach")
        assertEquals(listOf("DJI.JPG"), reopened.load().items.map { it.displayName })
        assertEquals(DocumentsContract.buildDocumentUri(AUTHORITY, "1234-ABCD:DCIM/DJI"), reopened.pickerStart())
        attach(201, "second-reattach")
        assertEquals(listOf("NEW.JPG"), reopened.load().items.map { it.displayName })
    }

    @Test
    fun legacyGrantIsReusedForItsMountedCard() = runTest {
        val resolver = context.contentResolver
        resolver.takePersistableUriPermission(tree("5678-EFAB:DCIM/Camera01"), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        resolver.takePersistableUriPermission(tree("1234-ABCD:DCIM/DJI"), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        attach(201, "usb-address")
        assertFalse(library.load().waitingForStorage)
        mount("5678-EFAB")
        assertEquals(listOf("OTHER.JPG"), library.load().items.map { it.displayName })
    }

    @Test
    fun rememberedFolderIsOnlyWaitingUntilItCanBeRead() = runTest {
        attach(200, "usb-address")
        mount("1234-ABCD")
        assertTrue(library.rememberFolder(tree("1234-ABCD:DCIM/Empty")))
        mount(null)
        assertTrue(library.load().waitingForStorage)
        mount("1234-ABCD")
        val empty = library.load()
        assertTrue(empty.hasSavedFolder)
        assertFalse(empty.waitingForStorage)
        assertTrue(empty.items.isEmpty())
    }

    private companion object {
        const val AUTHORITY = "com.android.externalstorage.documents"
    }
}
