package app.aaps.core.data.format

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

class DecimalFormatterSpec(pattern: String) {
    private val tl = ThreadLocal.withInitial {
        DecimalFormat(pattern, DecimalFormatSymbols(Locale.ENGLISH))
    }

    fun format(value: Double): String = tl.get().format(value)
}

object NumberFormat {
    val DECIMAL_2_UP_TO_3 = DecimalFormatterSpec("0.00#")
    val UP_TO_2_DECIMALS = DecimalFormatterSpec("0.##")
}
