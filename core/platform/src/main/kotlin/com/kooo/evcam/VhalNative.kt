package com.kooo.evcam

import android.util.Log

// libvhal_decoder.so exports Java_com_kooo_evcam_VhalNative_* by name, not RegisterNatives.
internal object VhalNative {
    val isLoaded = try {
        System.loadLibrary("vhal_decoder")
        true
    } catch (error: UnsatisfiedLinkError) {
        Log.e("VhalNative", "Cannot load vehicle decoder", error)
        false
    }

    @JvmStatic external fun getGrpcHost(): String
    @JvmStatic external fun getGrpcPort(): Int
    @JvmStatic external fun getStreamMethod(): String
    @JvmStatic external fun getSendAllMethod(): String
    @JvmStatic external fun decode(data: ByteArray): IntArray?
    @JvmStatic external fun configureCustomKey(speedPropId: Int, buttonPropId: Int, speedThreshold: Float)
}
