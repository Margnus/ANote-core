package dev.notecore.canvas.prototype

import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.Foundation.NSValue
import platform.posix.memcpy

/** Unfrozen ObjC export shim; internal renderer/types remain internal. No scheduling here. */
class AppleBrushJobExperiment internal constructor(internal val job: BrushRenderJobPoc) {
    val frame: FrameToken get() = job.frame
    val peakBytes: Long get() = job.peakBytes
    val nativeAllowance: Long get() = job.nativeCopyAllowanceBytes
    val width: Int get() = job.grid.width
    val height: Int get() = job.grid.height
    val completedPageSlices: Int get() = job.completedPageSlices
    val pageWork: Long get() = job.pageWork
    val primaryBudgetFailureWork: Long get() = job.primaryBudgetFailureWork
    val pageWorkBreakdown: String get() = job.pageWorkBreakdown
    val primaryWorkBreakdown: String get() = job.primaryWorkBreakdown
    val pageFailure: String? get() = job.pageFailure
    fun executeSlice(cancelled: () -> Boolean): AppleBrushResultExperiment? =
        try {
            val step = job.executeSlice(cancelled)
            if (step.more) null else AppleBrushResultExperiment(WorkResult.Succeeded(step))
        } catch (failure: Throwable) {
            AppleBrushResultExperiment(WorkResult.OutcomeUnknown("kotlin-compute", failure.toString().take(256)))
        }
    fun execute(cancelled: () -> Boolean): AppleBrushResultExperiment =
        // Kotlin exceptions must not cross an unannotated ObjC boundary and terminate the host.
        // Mint once here; Swift retries delivery of this exact wrapper, never this computation.
        AppleBrushResultExperiment(try { WorkResult.Succeeded(job.execute(cancelled)) }
            catch (failure: Throwable) { WorkResult.OutcomeUnknown("kotlin-compute", failure.toString().take(256)) })
    fun unknown(message: String): AppleBrushResultExperiment =
        AppleBrushResultExperiment(WorkResult.OutcomeUnknown("swift-compute", message.take(256)))
}
class AppleBrushResultExperiment internal constructor(internal val result: WorkResult<BrushRenderComputationPoc>) {
    val outcomeUnknown: Boolean get() = result is WorkResult.OutcomeUnknown
}
class AppleBrushReaderExperiment internal constructor(internal val reader: BrushRenderReaderPoc) {
    fun byteAt(offset: Int): Int = reader.byteAt(offset)
}
/** Synchronous worker-only raster port for the unfrozen preview. The tile address is
 * valid only during draw and must not escape in a context, image, provider, or callback. */
class AppleMixedInkRaster(
    internal val retainedBytes: Long,
    internal val objectBytes: (SceneObject) -> Long,
    internal val draw: (SceneObject, Long, Int, Int, Double, Double, Double, Long, Long) -> Long,
)

@OptIn(ExperimentalForeignApi::class)
private class AppleMixedPageRaster(private val port: AppleMixedInkRaster) : MixedPageRasterPoc {
    override val retainedResourceBytes = port.retainedBytes
    override fun retainedObjectBytes(obj: SceneObject): Long? = port.objectBytes(obj).takeIf { it > 0 }

    override fun rasterize(obj: SceneObject, grid: BrushTileGridPoc, target: ByteArray, scratchBytes: Long,
        maxWork: Long, cancelled: () -> Boolean,
    ): Long? {
        if (cancelled()) return null
        val work = target.usePinned {
            port.draw(obj, it.addressOf(0).rawValue.toLong(), grid.width, grid.height,
                grid.origin.x, grid.origin.y, grid.pixelSize, scratchBytes, maxWork)
        }
        return work.takeIf { it in 0..maxWork && !cancelled() }
    }
}

class AppleBrushOwnerExperiment(
    frame: FrameToken, layer: LayerId, residentBudget: Long, totalBudget: Long, maxJobs: Int,
    checkOwner: () -> Unit,
) {
    private val owner = BrushRenderOwnerPoc(frame, layer, residentBudget, totalBudget, maxJobs, checkOwner = checkOwner)
    private val check = checkOwner
    val chargedBytes: Long get() = owner.chargedBytes
    val retiredBytes: Long get() = owner.retiredBytes
    val isDrained: Boolean get() = owner.isDrained
    // Bounded catalog preparation on owner; only job.execute crosses to the existing worker.
    fun admit(stroke: StrokeObject, frame: FrameToken, originX: Double, originY: Double,
        width: Int, height: Int, pixelSize: Double, workingBytes: Long, nativeAllowance: Long,
    ): AppleBrushJobExperiment? = admitTile(stroke, frame, originX, originY, width, height, pixelSize,
        workingBytes, nativeAllowance, swept = false)

    fun admitSwept(stroke: StrokeObject, frame: FrameToken, originX: Double, originY: Double,
        width: Int, height: Int, pixelSize: Double, workingBytes: Long, nativeAllowance: Long,
    ): AppleBrushJobExperiment? = admitTile(stroke, frame, originX, originY, width, height, pixelSize,
        workingBytes, nativeAllowance, swept = true)

    private fun admitTile(stroke: StrokeObject, frame: FrameToken, originX: Double, originY: Double,
        width: Int, height: Int, pixelSize: Double, workingBytes: Long, nativeAllowance: Long, swept: Boolean,
    ): AppleBrushJobExperiment? {
        check()
        if (workingBytes <= 0 || nativeAllowance < 0 || width !in 1..128 || height !in 1..128 ||
            !originX.isFinite() || !originY.isFinite() || kotlin.math.abs(originX) > 1e9 || kotlin.math.abs(originY) > 1e9 ||
            !pixelSize.isFinite() || pixelSize !in 0.0001..1e6) return null
        val segments = if (swept) SweptDiscGeometryPoc.SEGMENT_EDGES else 1
        val catalog = (ChunkedBrushPoc.build(frame, stroke, segmentsPerChunk = segments) as? ChunkedBrushBuild.Ready)?.catalog ?: return null
        val grid = BrushTileGridPoc(PointD(originX, originY), width, height, pixelSize, 4)
        val rgb = stroke.brush.argb and 0xffffff
        val admission = if (swept) owner.admitSwept(catalog, frame, stroke.layerId, grid, rgb, workingBytes, nativeAllowance)
        else owner.admit(catalog, frame, stroke.layerId, grid, rgb, workingBytes, nativeAllowance)
        return (admission as? BrushRenderAdmissionPoc.Accepted)?.let { AppleBrushJobExperiment(it.job) }
    }
    fun reject(job: AppleBrushJobExperiment): Boolean = owner.rejectDispatch(job.job)
    fun admitPage(scene: SceneSnapshot, frame: FrameToken, layer: LayerId, originX: Double, originY: Double,
        width: Int, height: Int, pixelSize: Double, workingBytes: Long, nativeAllowance: Long,
        maxEdgeTests: Long = 20_000_000, staged: Boolean = false,
    ): AppleBrushJobExperiment? = admitPageWithRaster(scene, frame, layer, originX, originY, width, height,
        pixelSize, workingBytes, nativeAllowance, maxEdgeTests, staged, null)

    fun admitMixedPage(scene: SceneSnapshot, frame: FrameToken, layer: LayerId, originX: Double, originY: Double,
        width: Int, height: Int, pixelSize: Double, workingBytes: Long, nativeAllowance: Long,
        maxEdgeTests: Long, mixed: AppleMixedInkRaster, retryAtLowerSampling: Boolean,
    ): AppleBrushJobExperiment? = admitPageWithRaster(scene, frame, layer, originX, originY, width, height,
        pixelSize, workingBytes, nativeAllowance, maxEdgeTests, true, AppleMixedPageRaster(mixed), retryAtLowerSampling)

    private fun admitPageWithRaster(scene: SceneSnapshot, frame: FrameToken, layer: LayerId, originX: Double, originY: Double,
        width: Int, height: Int, pixelSize: Double, workingBytes: Long, nativeAllowance: Long,
        maxEdgeTests: Long, staged: Boolean, raster: MixedPageRasterPoc?, retryAtLowerSampling: Boolean = false,
    ): AppleBrushJobExperiment? {
        check()
        if (workingBytes <= 0 || nativeAllowance < 0 || maxEdgeTests <= 0 || width !in 1..4096 || height !in 1..4096 || width.toLong() * height > 8388608 ||
            !originX.isFinite() || !originY.isFinite() || kotlin.math.abs(originX) > 1e9 || kotlin.math.abs(originY) > 1e9 ||
            !pixelSize.isFinite() || pixelSize !in 0.0001..1e6 ||
            kotlin.math.abs(originX + ((width - 1) / 128) * 128 * pixelSize) > 1e9 ||
            kotlin.math.abs(originY + ((height - 1) / 128) * 128 * pixelSize) > 1e9) return null
        return (owner.admitPage(scene, frame, layer,
            // The staged preview uses Android's same 2x2 profile and unchanged work cap.
            BrushFrameGridPoc(PointD(originX, originY), width, height, pixelSize, if (staged) 2 else 4),
            workingBytes, nativeAllowance, maxEdgeTests, staged, raster, retryAtLowerSampling) as? BrushRenderAdmissionPoc.Accepted)
            ?.let { AppleBrushJobExperiment(it.job) }
    }
    fun receive(job: AppleBrushJobExperiment, result: AppleBrushResultExperiment): Boolean = owner.receive(job.job, result.result)
    fun acknowledge(job: AppleBrushJobExperiment): String = owner.acknowledge(job.job).name
    fun cancel(job: AppleBrushJobExperiment): Boolean = owner.cancel(job.job)
    fun expect(frame: FrameToken, layer: LayerId): Boolean = owner.expect(frame, layer)
    fun close() = owner.close()
    fun reconcileNoOutput(job: AppleBrushJobExperiment): Boolean = owner.reconcileNoOutput(job.job)
    fun borrowNative(job: AppleBrushJobExperiment): AppleBrushReaderExperiment? = owner.borrowNative(job.job)?.let(::AppleBrushReaderExperiment)
    /** Synchronous copy to caller-owned storage of exactly byteCount writable bytes. */
    @OptIn(ExperimentalForeignApi::class)
    fun copyNativePixels(reader: AppleBrushReaderExperiment, destination: NSValue, byteCount: Int): Boolean {
        val source = reader.reader
        if (!owner.canCopyNative(source) || destination.objCType?.toKString() != "^v") return false
        val pixels = source.token().value
        if (pixels.logicalBytes != byteCount.toLong() || byteCount.toLong() * 2 > source.nativeCopyAllowanceBytes)
            return false
        return memScoped {
            val address = alloc<COpaquePointerVar>()
            destination.getValue(address.ptr, sizeOf<COpaquePointerVar>().toULong())
            val target = address.value ?: return@memScoped false
            pixels.readBytesForNativeCopy { bytes ->
                bytes.usePinned { memcpy(target, it.addressOf(0), byteCount.toULong()) }
            }
            true
        }
    }
    fun canPublish(reader: AppleBrushReaderExperiment): Boolean = owner.canPublish(reader.reader)
    fun release(reader: AppleBrushReaderExperiment, unknown: Boolean): Boolean = owner.completeNativeRelease(reader.reader,
        if (unknown) ResourceReleaseOutcome.UNKNOWN else ResourceReleaseOutcome.RELEASED)
    fun reconcileReleased(reader: AppleBrushReaderExperiment): Boolean = owner.reconcileNativeReleased(reader.reader)
}
