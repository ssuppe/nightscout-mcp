package app.aaps.core.interfaces.utils.fabric

interface FabricPrivacy {
    fun logException(throwable: Throwable)
}

object NoopFabricPrivacy : FabricPrivacy {
    override fun logException(throwable: Throwable) {
        // No-op in standalone simulator
    }
}
