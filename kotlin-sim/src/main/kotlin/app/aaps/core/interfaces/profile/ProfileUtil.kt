package app.aaps.core.interfaces.profile

import app.aaps.core.data.configuration.Constants
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.roundToInt

interface ProfileUtil {
    fun fromMgdlToStringInUnits(valueMgdl: Double): String
}

class SimProfileUtil(private val useMmol: Boolean = true) : ProfileUtil {
    private val mmolFmt = ThreadLocal.withInitial {
        DecimalFormat("0.0", DecimalFormatSymbols(Locale.ENGLISH))
    }

    override fun fromMgdlToStringInUnits(valueMgdl: Double): String {
        if (!valueMgdl.isFinite()) return valueMgdl.toString()
        return if (useMmol) {
            mmolFmt.get().format(valueMgdl * Constants.MGDL_TO_MMOLL)
        } else {
            valueMgdl.roundToInt().toString()
        }
    }
}
