package io.github.hyird.evcam.service.preview

import android.view.Surface
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.media.camera.CameraEngine

/** Main UI uses the separate composite surface. Blind-spot overlays preempt lens adjustment. */
internal class PreviewLeaseManager(
    private val engine: CameraEngine,
    private val displayOn: () -> Boolean,
) {
    enum class Owner { FISHEYE, BLIND_SPOT }
    private class Lease(val owner: Owner, val surface: Surface)
    private val leases = arrayOfNulls<Lease>(CAMERA_SLOT_COUNT)

    fun hasBlindSpot(): Boolean = leases.any { it?.owner == Owner.BLIND_SPOT }

    fun attach(index: Int, surface: Surface, owner: Owner, correction: BlindSpotCorrection? = null) {
        if (index !in leases.indices || !displayOn() || !surface.isValid) return
        if (owner == Owner.FISHEYE && hasBlindSpot()) return
        val blindSpot = owner == Owner.BLIND_SPOT
        if (engine.attachPreviewSurface(index, surface, blindSpot = blindSpot, correction = if (blindSpot) correction else null)) {
            leases[index] = Lease(owner, surface)
        }
    }

    fun updateBlindSpotCorrection(index: Int, correction: BlindSpotCorrection) {
        if (leases.getOrNull(index)?.owner != Owner.BLIND_SPOT) return
        engine.setPrimaryPreviewCorrection(index, correction)
    }

    fun detach(index: Int, surface: Surface) {
        if (leases.getOrNull(index)?.surface !== surface) return
        leases[index] = null
        engine.detachPreviewSurface(index)
    }

    fun clear() {
        leases.forEachIndexed { index, lease -> if (lease != null) detach(index, lease.surface) }
    }
}
