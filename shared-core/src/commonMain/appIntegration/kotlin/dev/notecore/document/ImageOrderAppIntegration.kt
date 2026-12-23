package dev.notecore.document

import dev.notecore.canvas.prototype.Affine2D
import dev.notecore.canvas.prototype.BoundsD
import dev.notecore.canvas.prototype.ObjectId
import dev.notecore.canvas.prototype.PointD

/**
 * Public app-integration facade for immutable image references and object Z-order (OBJ-03/05 MVP).
 *
 * Lives in `appIntegration` so it stays outside the reviewed C1-3 SDK candidate surface while
 * sharing one canonical `PagedPreviewNotebook` / `MemoryDocumentAuthority` across Android and iOS.
 */
enum class ImageFormatKind { PNG, JPEG }

data class ImageBoxViewModel(
    val id: String,
    val sha256: String,
    val byteCount: Long,
    val format: ImageFormatKind,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val exifOrientation: Int,
    val transform: Affine2D,
    val bounds: BoundsD,
    val objectRevision: Long,
)

data class ImageDecodeSizing(
    val sampleSize: Int,
    val maxWidth: Int,
    val maxHeight: Int,
    val argbByteUpperBound: Long,
)

object ImageOrderSessionFacade {
    private fun toViewModel(obj: ImageSceneObject): ImageBoxViewModel = ImageBoxViewModel(
        id = obj.id.value,
        sha256 = obj.original.sha256,
        byteCount = obj.original.byteCount,
        format = when (obj.original.format) {
            EncodedImageFormat.PNG -> ImageFormatKind.PNG
            EncodedImageFormat.JPEG -> ImageFormatKind.JPEG
        },
        pixelWidth = obj.original.pixelWidth,
        pixelHeight = obj.original.pixelHeight,
        exifOrientation = obj.original.exifOrientation,
        transform = obj.transform,
        bounds = obj.bounds(),
        objectRevision = obj.objectRevision,
    )

    fun listImages(notebook: PagedPreviewNotebook): List<ImageBoxViewModel> =
        notebook.pageImages().map(::toViewModel)

    fun findImage(notebook: PagedPreviewNotebook, id: String): ImageBoxViewModel? =
        listImages(notebook).firstOrNull { it.id == id }

    /** Topmost-first hit test in page coordinates; paper background is never selected. */
    fun hitTestImage(notebook: PagedPreviewNotebook, sceneX: Double, sceneY: Double): ImageBoxViewModel? =
        listImages(notebook).asReversed().firstOrNull { img ->
            sceneX >= img.bounds.left && sceneX <= img.bounds.right &&
                sceneY >= img.bounds.top && sceneY <= img.bounds.bottom
        }

    fun insertImage(
        notebook: PagedPreviewNotebook,
        sha256: String,
        byteCount: Long,
        format: ImageFormatKind,
        pixelWidth: Int,
        pixelHeight: Int,
        exifOrientation: Int,
        topLeftX: Double,
        topLeftY: Double,
        maxDisplayWidth: Double = 280.0,
    ): String? {
        val orientation = ImageOrientationRules.resolve(pixelWidth, pixelHeight, exifOrientation)
        val mapping = orientation.mapping ?: return null
        val scale = if (mapping.width > maxDisplayWidth) maxDisplayWidth / mapping.width else 1.0
        val ref = OriginalImageRef(
            sha256 = sha256,
            byteCount = byteCount,
            format = when (format) {
                ImageFormatKind.PNG -> EncodedImageFormat.PNG
                ImageFormatKind.JPEG -> EncodedImageFormat.JPEG
            },
            pixelWidth = pixelWidth,
            pixelHeight = pixelHeight,
            exifOrientation = exifOrientation,
        )
        return notebook.insertImage(ref, PointD(topLeftX, topLeftY), scale)?.value
    }

    fun moveImage(notebook: PagedPreviewNotebook, id: String, dx: Double, dy: Double): Boolean =
        notebook.transformImage(ObjectId(id), dx = dx, dy = dy, scaleFactor = 1.0, rotationDegrees = 0.0)

    fun scaleImage(notebook: PagedPreviewNotebook, id: String, scaleFactor: Double): Boolean =
        notebook.transformImage(ObjectId(id), dx = 0.0, dy = 0.0, scaleFactor = scaleFactor, rotationDegrees = 0.0)

    fun rotateImage(notebook: PagedPreviewNotebook, id: String, rotationDegrees: Double): Boolean =
        notebook.transformImage(ObjectId(id), dx = 0.0, dy = 0.0, scaleFactor = 1.0, rotationDegrees = rotationDegrees)

    fun deleteImage(notebook: PagedPreviewNotebook, id: String): Boolean =
        notebook.deleteImage(ObjectId(id))

    fun bringToFront(notebook: PagedPreviewNotebook, id: String): Boolean =
        notebook.reorderObjects(listOf(ObjectId(id)), ObjectOrderDirection.FRONT)

    fun sendToBack(notebook: PagedPreviewNotebook, id: String): Boolean =
        notebook.reorderObjects(listOf(ObjectId(id)), ObjectOrderDirection.BACK)

    fun pageDrawOrder(notebook: PagedPreviewNotebook): List<String> = buildList {
        notebook.forEachVisibleObject { add(it.id.value) }
    }

    fun planDecodeSampleSize(
        pixelWidth: Int,
        pixelHeight: Int,
        exifOrientation: Int,
        requiredWidth: Int,
        requiredHeight: Int,
        maxSourcePixels: Long = 32_000_000L,
        maxDecodedBytes: Long = 16L * 1024L * 1024L,
    ): ImageDecodeSizing? {
        val plan = ImageDecodeRules.plan(
            pixelWidth, pixelHeight, exifOrientation, requiredWidth, requiredHeight, maxSourcePixels, maxDecodedBytes
        ).plan ?: return null
        return ImageDecodeSizing(plan.sampleSize, plan.maxWidth, plan.maxHeight, plan.argbByteUpperBound)
    }
}
