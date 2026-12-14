package io.github.hyird.evcam.domain.settings

data class FisheyeParams(
    val label: String,
    val k1: Float,
    val k2: Float,
    val k3: Float = 0f,
    val k4: Float = 0f,
    val zoom: Float,
    val centerX: Float = 0.5f,
    val centerY: Float = 0.5f,
    val fx: Float = DEFAULT_SOURCE_WIDTH,
    val fy: Float = DEFAULT_SOURCE_HEIGHT,
    val sourceWidth: Float = DEFAULT_SOURCE_WIDTH,
    val sourceHeight: Float = DEFAULT_SOURCE_HEIGHT,
) {
    companion object {
        private const val DEFAULT_SOURCE_WIDTH = 1920.0f
        private const val DEFAULT_SOURCE_HEIGHT = 1536.0f

        private val DEFAULT_PARAMS = listOf(
            FisheyeParams(label = "前", k1 = 0.82f, k2 = 0.22f, zoom = 1.42f),
            FisheyeParams(label = "后", k1 = 0.78f, k2 = 0.20f, zoom = 1.38f),
            FisheyeParams(label = "左", k1 = 0.64f, k2 = 0.16f, zoom = 1.30f),
            FisheyeParams(label = "右", k1 = 0.66f, k2 = 0.17f, zoom = 1.32f),
        )

        private val AVM_960_PARAMS = listOf(
            FisheyeParams(
                label = "前",
                k1 = 0.147177f, k2 = -0.0687642f, k3 = 0.0210056f, k4 = -0.00258953f,
                zoom = 1.65f,
                centerX = 959.241943f / DEFAULT_SOURCE_WIDTH,
                centerY = 765.424133f / DEFAULT_SOURCE_HEIGHT,
                fx = 444.355f, fy = 444.942f,
            ),
            FisheyeParams(
                label = "后",
                k1 = 0.148636f, k2 = -0.068947f, k3 = 0.0208133f, k4 = -0.00253161f,
                zoom = 1.65f,
                centerX = 954.304443f / DEFAULT_SOURCE_WIDTH,
                centerY = 765.962280f / DEFAULT_SOURCE_HEIGHT,
                fx = 445.043f, fy = 445.644f,
            ),
            FisheyeParams(
                label = "左",
                k1 = 0.1463f, k2 = -0.0673148f, k3 = 0.0199799f, k4 = -0.00235741f,
                zoom = 1.4f,
                centerX = 962.442444f / DEFAULT_SOURCE_WIDTH,
                centerY = 765.679626f / DEFAULT_SOURCE_HEIGHT,
                fx = 445.762f, fy = 445.645f,
            ),
            FisheyeParams(
                label = "右",
                k1 = 0.146899f, k2 = -0.0681913f, k3 = 0.0202973f, k4 = -0.00245689f,
                zoom = 1.4f,
                centerX = 961.560730f / DEFAULT_SOURCE_WIDTH,
                centerY = 763.426758f / DEFAULT_SOURCE_HEIGHT,
                fx = 444.029f, fy = 444.427f,
            ),
        )

        fun avm960ForIndex(index: Int): FisheyeParams = AVM_960_PARAMS.getOrElse(index) { AVM_960_PARAMS.first() }

        fun defaultForIndex(index: Int): FisheyeParams = DEFAULT_PARAMS.getOrElse(index) { DEFAULT_PARAMS.first() }

        fun summary(params: List<FisheyeParams>): String = params.joinToString("；") { param ->
            "${param.label}:k1=${param.k1},k2=${param.k2},k3=${param.k3},k4=${param.k4},zoom=${param.zoom},center=${param.centerX}/${param.centerY},fx=${param.fx},fy=${param.fy},size=${param.sourceWidth}x${param.sourceHeight}"
        }
    }
}
