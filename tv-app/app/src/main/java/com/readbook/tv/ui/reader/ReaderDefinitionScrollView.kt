package com.readbook.tv.ui.reader

import android.content.Context
import android.content.res.Configuration
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View.MeasureSpec
import android.view.ViewGroup.MarginLayoutParams
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.readbook.tv.R
import kotlin.math.roundToInt

/** Fit the lookup text to the viewport before allowing the full entry to scroll. */
class ReaderDefinitionScrollView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ScrollView(context, attrs) {
    private lateinit var word: TextView
    private lateinit var meaning: TextView

    private var fittedWidth = 0
    private var fittedHeight = 0

    override fun onFinishInflate() {
        super.onFinishInflate()
        word = findViewById(R.id.lookupWord)
        meaning = findViewById(R.id.lookupMeaning)
        word.doAfterTextChanged { invalidateFit() }
        meaning.doAfterTextChanged { invalidateFit() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        invalidateFit()
    }

    private fun invalidateFit() {
        fittedWidth = 0
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maximum = (232 * resources.displayMetrics.density).roundToInt()
        val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maximum
            else minOf(maximum, MeasureSpec.getSize(heightMeasureSpec))
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val height = limit - paddingTop - paddingBottom
        if (width > 0 && height > 0 && (width != fittedWidth || height != fittedHeight)) {
            val widthSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
            val gap = (meaning.layoutParams as MarginLayoutParams).topMargin
            val titleHeight = word.fitText(widthSpec, height - gap, 18..26, preferredLines = 1)
            meaning.fitText(widthSpec, height - titleHeight - gap, 16..20)
            fittedWidth = width
            fittedHeight = height
        }
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
    }

    private fun TextView.fitText(widthSpec: Int, height: Int, sizesSp: IntRange, preferredLines: Int = Int.MAX_VALUE): Int {
        fun measureAt(sp: Int): Boolean {
            val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp.toFloat(), resources.displayMetrics)
            if (textSize != px) setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
            // Measure the real TextView, including fallback fonts, wrapping and line spacing.
            measure(widthSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            return measuredHeight <= height && lineCount <= preferredLines
        }
        if (measureAt(sizesSp.last)) return measuredHeight
        var low = sizesSp.first
        var high = sizesSp.last - 1
        while (low < high) {
            val candidate = (low + high + 1) / 2
            if (measureAt(candidate)) low = candidate else high = candidate - 1
        }
        // At the minimum, keep every line (also for a long unbroken English word).
        measureAt(low)
        return measuredHeight
    }
}
