package app.aaps.core.data.configuration

import kotlin.math.round

object Constants {
    const val MMOLL_TO_MGDL = 18.01559
    const val MGDL_TO_MMOLL = 1.0 / MMOLL_TO_MGDL
    const val DEFAULT_DIA = 5.0
    const val NORMAL_TARGET_MGDL = 99
    const val OLD_BG_MINUTES = 9L
    const val DEVIATION_TO_BE_EQUAL = 2.0

    fun isAboveNormalTarget(targetMgdl: Double): Boolean = round(targetMgdl) > NORMAL_TARGET_MGDL
    fun isBelowNormalTarget(targetMgdl: Double): Boolean = round(targetMgdl) < NORMAL_TARGET_MGDL
}
