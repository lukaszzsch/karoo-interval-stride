package com.daviddokakis.karoointerval

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import io.hammerhead.karooext.models.ViewConfig

/** Turns a [ScreenState] into the RemoteViews shown in the Karoo data field. */
class ScreenRenderer(private val context: Context, private val config: ViewConfig) {

    /**
     * Where colours come from: [context] (Auto: the Karoo's own day/night mode), or a context forced
     * to Dark or Light (Settings → Appearance). The chart and gauge are drawn from it too.
     */
    private var res: Context = context
    private var resFor: Appearance = Appearance.AUTO
    private var chart = ChartRenderer(context)
    private var powerChart = PowerHistoryChart(context)
    private var gauge = GaugeRenderer(context)

    private fun useAppearance(a: Appearance) {
        if (a == resFor) return
        resFor = a
        res = a.apply(context)
        chart = ChartRenderer(res)
        powerChart = PowerHistoryChart(res)
        gauge = GaugeRenderer(res)
    }

    /**
     * Dark / Light forced: the Karoo resolves the layout's XML colours in its own mode, so paint the
     * field's background and re-apply every XML colour (ThemeOverrides, generated from the layouts)
     * from [res]. Auto: nothing to do.
     */
    private fun applyAppearance(v: RemoteViews, layout: Int) {
        if (resFor == Appearance.AUTO || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        v.setInt(R.id.field_root, "setBackgroundColor", color(R.color.bg))
        for (op in ThemeOverrides.forLayout(layout)) {
            val c = color(op.color)
            when (op.kind) {
                ThemeOverrides.Kind.TEXT -> v.setTextColor(op.id, c)
                ThemeOverrides.Kind.TINT -> v.setInt(op.id, "setColorFilter", c)
                ThemeOverrides.Kind.BG -> v.setColorStateList(op.id, "setBackgroundTintList", opaque(c))
                ThemeOverrides.Kind.BG_COLOR -> v.setInt(op.id, "setBackgroundColor", c)
                ThemeOverrides.Kind.PROGRESS -> {
                    v.setColorStateList(op.id, "setProgressTintList", opaque(c))
                    if (op.color2 != 0) v.setColorStateList(op.id, "setProgressBackgroundTintList", opaque(color(op.color2)))
                }
            }
        }
    }

    /**
     * A background swapped in while rendering. With Dark / Light forced it's tinted with its colour
     * in that mode (the drawable's own alpha, e.g. a tonal wash or a fade, is kept).
     */
    private fun setBg(v: RemoteViews, id: Int, drawable: Int) {
        v.setInt(id, "setBackgroundResource", drawable)
        if (resFor == Appearance.AUTO || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        ThemeOverrides.drawableColor[drawable]?.let { v.setColorStateList(id, "setBackgroundTintList", opaque(color(it))) }
    }

    /** A tint that replaces a drawable's colour but keeps its alpha. */
    private fun opaque(c: Int) = android.content.res.ColorStateList.valueOf(c or 0xFF000000.toInt())
    private val density = context.resources.displayMetrics.density

    /** The layout is designed for a Karoo 3 full page (~255x385 dp); scale to the real field size. */
    private val scale: Float = run {
        val (w, h) = config.viewSize
        if (w <= 0 || h <= 0) 1f else minOf(w / (REF_W_DP * density), h / (REF_H_DP * density)).coerceIn(0.5f, 1.6f)
    }
    private var blinkOn = true
    private val chartHeightPx = (CHART_DP * density * scale).toInt()

    private val nextIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_NEXT, 1) }
    private val pauseIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_PAUSE, 2) }
    private val previousIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_PREVIOUS, 3) }
    private val chartIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_TOGGLE_CHART, 5) }
    private val jumpNowIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_JUMP_NOW, 6) }
    private val cancelSelectionIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_CANCEL_SELECTION, 8) }
    private val confirmIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_CONFIRM_SELECTION, 9) }
    private val cancelMoveIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_CANCEL_MOVE, 10) }
    private val dismissCancelledIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_DISMISS_MOVE_CANCELLED, 11) }
    private val targetToggleIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_TOGGLE_TARGET, 12) }
    private val lapHrToggleIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_TOGGLE_LAP_HR, 14) }
    private val lapNpToggleIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_TOGGLE_LAP_NP, 13) }
    private val clockToggleIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_TOGGLE_CLOCK, 16) }
    private val freeChartIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_TOGGLE_FREE_CHART, 17) }
    private val freePowerIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_FREE_POWER, 18) }
    private val freeHrIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_FREE_HR, 19) }
    private val cadTileIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_CAD_TILE, 20) }

    /** The cadence tile's label for the lap / ride average (null: cadence now). */
    private fun cadTileLabel(s: ScreenState): String? = when (s.cadTile) {
        1 -> context.getString(R.string.lap_cadence)
        2 -> context.getString(R.string.ride_cadence)
        else -> null
    }
    private val wattsColorIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_TOGGLE_WATTS_COLOR, 7) }
    private val leftTileIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_LEFT_TILE, 20) }
    private val rightTileIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_RIGHT_TILE, 21) }
    private val infoIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_TOGGLE_INFO, 22) }
    private val infoScopeIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_INFO_SCOPE, 24) }
    private val freeClockIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_FREE_CLOCK, 23) }
    private val freeFocusIntent: PendingIntent by lazy { actionIntent(ActionReceiver.ACTION_FREE_FOCUS, 25) }
    private val rateIntent: PendingIntent by lazy {
        PendingIntent.getActivity(
            context,
            15,
            Intent(context, RateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
    private val settingsIntent: PendingIntent by lazy {
        PendingIntent.getActivity(
            context,
            4,
            Intent(context, SetupActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(SetupActivity.EXTRA_FROM_RIDE, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun render(state: ScreenState): RemoteViews {
        // Debug builds show demo data; in release builds this returns the real state unchanged.
        val s = DemoData.apply(state)
        useAppearance(s.appearance)
        karooNow = s.karooStyle
        if (s.infoOpen) return if (s.plan != null && !s.finished) renderWorkoutInfo(s, s.plan) else renderRideInfo(s)
        // No workout, or the workout is done and the ride goes on: the free-ride screen.
        if (s.plan == null || s.finished) return renderFreeRide(s)
        // The Gauge watts mode has its own layout; the other four share the classic one. Each has
        // a "Karoo native styling" twin (setting on the Account page).
        val gaugeMode = s.wattsMode == WattsMode.GAUGE
        val karoo = s.karooStyle
        val layout = when {
            gaugeMode && karoo -> R.layout.field_interval_gauge_karoo
            gaugeMode -> R.layout.field_interval_gauge
            karoo -> R.layout.field_interval_karoo
            else -> R.layout.field_interval
        }
        val v = RemoteViews(context.packageName, layout)
        applyAppearance(v, layout)
        // The cell values' texts, so a Karoo-style cell can shrink a value that's too wide.
        lapText = (if (s.lapShowsNp) s.lapNp else s.lapAvg)?.toString() ?: "--"
        targetText = s.shownRange.let { band ->
            if (s.targetShowsRange && band != null) "${band.first}–${band.last}" else s.target?.toString() ?: "--"
        }
        hrText = s.heartRate?.toString() ?: "--"
        // Cadence against the step's target: -1 too low, 0 in, 1 too high, null no target / no rpm.
        val liveCad = s.cadence?.takeIf { it > 0 }
        // Tap the tile: cadence now → lap average → ride average. Only "now" is judged against
        // the step's target (colours and arrows).
        val cadState = if (liveCad != null && s.cadTile == 0) s.currentStep?.cadenceState(liveCad) else null
        // An arrow tells which way to go even when the colours don't show (sunlight): ↑ spin faster.
        cadText = when (s.cadTile) {
            1 -> s.lapCadence?.toString() ?: "--"
            2 -> s.rideCadence?.toString() ?: "--"
            else -> liveCad?.let { (when (cadState) { -1 -> "\u2191"; 1 -> "\u2193"; else -> "" }) + it } ?: "--"
        }
        cadTileShown = (s.cadence ?: 0) > 0 || s.currentStep?.cadenceRange != null
        // While a jump is chosen or counting down, the Target tile shows "174 → 189": the Lap avg
        // tile steps aside so it fits (the gauge layouts show the target in the top row instead).
        lapHiddenForJump = !gaugeMode && s.landStep != null
        intensityPct = s.intensityPct
        val top = topOf(s, gaugeMode, free = false)
        if (top == TopRow.CADENCE) cadTileShown = false
        if (gaugeMode && top != TopRow.TARGET) hrText = gaugeTargetText(s) // the HR tile shows the target
        // Tiles set in Settings › Lewy / Prawy kafelek (null: never set, as above)
        val leftShow = tileShow(s, s.leftTile, s.leftTileIndex, karoo)
        val rightShow = tileShow(s, s.rightTile, s.rightTileIndex, karoo)
        leftShow?.let { lapText = it.value }
        // Lap average against the interval's target range, like the cadence tile: -1 under, 0 in,
        // 1 over; null when the tile shows something else, on a ramp, or with no workout running.
        val lapShowsAvg = leftShow?.metric?.let { it == TileMetric.LAP_AVG } ?: !s.lapShowsNp
        val lapState = s.lapAvg?.takeIf { lapShowsAvg && !lapHiddenForJump && !s.waiting && !s.finished && !s.workoutPaused && s.currentStep?.isRamp != true }
            ?.let { avg -> s.targetRange?.let { r -> if (avg < r.first) -1 else if (avg > r.last) 1 else 0 } }
        if (lapState != null) lapText = (when (lapState) { -1 -> "\u2191"; 1 -> "\u2193"; else -> "" }) + s.lapAvg
        rightShow?.let { if (gaugeMode) hrText = it.value else targetText = it.value }
        leftTileGone = leftShow === TileShow.HIDDEN
        rightTileGone = rightShow === TileShow.HIDDEN
        // Every tile left out: no tile row, the watts (or the gauge) take its room.
        val tilesRowGone = leftTileGone && rightTileGone && !cadTileShown
        applyTextSizes(v, gaugeMode, karoo)

        v.setViewVisibility(R.id.content, View.VISIBLE)
        v.setViewVisibility(R.id.btn_settings, View.VISIBLE)
        v.setViewVisibility(R.id.btn_pause, View.VISIBLE)
        v.setOnClickPendingIntent(R.id.btn_settings, settingsIntent)
        // ⓘ: the whole workout so far (indoors and out)
        v.setViewVisibility(R.id.btn_info, View.VISIBLE)
        v.setInt(R.id.btn_info_icon, "setColorFilter", color(R.color.text))
        v.setInt(R.id.btn_info_icon, "setImageAlpha", ICON_ALPHA)
        v.setOnClickPendingIntent(R.id.btn_info, infoIntent)

        // 3 s average power. Tap to cycle how the target range shows: plain, coloured number,
        // coloured background behind the top of the screen, both, or the power gauge.
        val range = rangeState(s)
        val wattsColor = if (s.wattsMode.colorsText && range != null) {
            when (range) {
                RangeState.UNDER -> R.color.watts_under
                RangeState.NEAR -> R.color.watts_near
                RangeState.IN -> R.color.watts_in_range
                RangeState.OVER -> R.color.watts_over
            }
        } else {
            R.color.text
        }
        if (gaugeMode) {
            val gaugeW = (config.viewSize.first - 16 * density).toInt()
            if (gaugeW > 0) {
                val extra = if (tilesRowGone) ((if (karoo) 54 else 52) * density * scale).toInt() else 0
                gauge.redOutside = s.gaugeRedOutside
                gauge.nearWatts = s.nearRangeWatts
                v.setImageViewBitmap(R.id.gauge, gauge.render(gaugeW, gaugeHeightPx(karoo, s.navigating) + extra, s.power3s, s.target, s.targetRange, color(wattsColor), karoo))
            }
        } else {
            v.setTextViewText(R.id.watts, s.power3s?.toString() ?: "--")
            v.setTextColor(R.id.watts, color(wattsColor))
        }
        val upperBg = if (s.wattsMode.colorsBackground && range != null) {
            when (range) {
                RangeState.UNDER -> R.drawable.bg_range_under
                RangeState.NEAR -> R.drawable.bg_range_near
                RangeState.IN -> R.drawable.bg_range_in
                RangeState.OVER -> R.drawable.bg_range_over
            }
        } else {
            0 // no background
        }
        // The range tint is the background of the upper part: the bottom layer, behind the watts,
        // tiles and everything else there, in every theme.
        if (upperBg != 0) setBg(v, R.id.upper, upperBg) else v.setInt(R.id.upper, "setBackgroundResource", 0)
        // On a tint, the tile labels use the full text colour so they stay readable (>= 7:1).
        // Karoo native styling: labels in the text colour, like Karoo's own fields.
        val labelColor = color(if (upperBg != 0 || karoo) R.color.text else R.color.text_secondary)
        v.setTextColor(R.id.lap_avg_label, labelColor)
        v.setTextColor(if (gaugeMode) R.id.hr_label else R.id.target_label, labelColor)
        // Karoo style: green icons turn black (the text colour) on the range tint, so they show.
        if (karoo) {
            val iconColor = color(if (upperBg != 0) R.color.text else R.color.karoo_green)
            val icons = if (gaugeMode) listOf(R.id.icon_timer, R.id.icon_lap, R.id.icon_bolt)
            else listOf(R.id.icon_timer, R.id.icon_lap, R.id.icon_bolt, R.id.icon_target)
            icons.forEach { v.setInt(it, "setColorFilter", iconColor) }
        }
        v.setOnClickPendingIntent(if (gaugeMode) R.id.gauge else R.id.watts, wattsColorIntent)
        v.setTextViewText(R.id.hr, s.heartRate?.toString() ?: "--")

        // Pause / resume (top right). Paused by you: green half-pill with a filled play symbol.
        // Ride paused by Karoo: hidden, since the workout resumes with the ride.
        val ridePaused = s.paused
        // Before START the green play pill is the start button (tap again to cancel the countdown).
        val resumeShown = (s.workoutPaused || s.waiting) && !ridePaused
        // Small grey pause button normally; the big green resume half-pill while you've paused.
        v.setViewVisibility(
            R.id.btn_pause,
            when {
                resumeShown -> View.GONE
                ridePaused -> View.INVISIBLE
                else -> View.VISIBLE
            },
        )
        v.setViewVisibility(R.id.btn_resume, if (resumeShown) View.VISIBLE else View.GONE)
        // Tonal: the text colour at 55%, so a range tint shows through (a translucent tint colour
        // alone comes out solid on the Karoo).
        v.setInt(R.id.btn_pause_icon, "setColorFilter", color(R.color.text))
        v.setInt(R.id.btn_pause_icon, "setImageAlpha", ICON_ALPHA)
        v.setOnClickPendingIntent(R.id.btn_pause, pauseIntent)
        v.setOnClickPendingIntent(R.id.btn_resume, pauseIntent)

        // Interval number, or a yellow box while paused, or "Workout complete"
        if (ridePaused || s.workoutPaused) {
            v.setViewVisibility(R.id.interval_label, View.GONE)
            v.setViewVisibility(R.id.paused_box, View.VISIBLE)
            if (karoo) v.setViewVisibility(R.id.icon_timer, View.GONE)
            if (karoo) v.setViewVisibility(R.id.paused_spacer, View.VISIBLE)
            v.setTextViewText(
                R.id.paused_text,
                context.getString(if (ridePaused) R.string.workout_auto_paused else R.string.workout_paused),
            )
            // Blink the pause icon: flip on every redraw (Karoo redraws a field about once a second).
            blinkOn = !blinkOn
            v.setInt(R.id.paused_icon, "setImageAlpha", if (blinkOn) 255 else 70)
            // The resume button pulses in step, between its two greens.
            if (resumeShown) {
                val (on, off) = if (karoo) R.drawable.bg_resume_karoo to R.drawable.bg_resume_karoo_alt else R.drawable.bg_resume to R.drawable.bg_resume_alt
                setBg(v, R.id.btn_resume, if (blinkOn) on else off)
            }
        } else {
            v.setViewVisibility(R.id.interval_label, View.VISIBLE)
            v.setViewVisibility(R.id.paused_box, View.GONE)
            if (karoo) v.setViewVisibility(R.id.icon_timer, View.VISIBLE)
            if (karoo) v.setViewVisibility(R.id.paused_spacer, View.GONE)
            if (s.waiting) {
                // Waiting for START: "Tap ▶ to start" (or the start countdown), the pill pulsing.
                // Before the ride on a trainer profile the Karoo's start button starts both; on a
                // profile without ERG with the trainer sending power, an orange hint instead.
                val hint = s.countdown == null && s.trainerOutdoor
                v.setTextViewText(
                    R.id.interval_label,
                    s.countdown?.let { context.getString(R.string.start_countdown, it) } ?: when {
                        hint -> context.getString(R.string.trainer_outdoor_hint)
                        s.indoor && s.rideIdle -> context.getString(R.string.press_karoo_start)
                        else -> context.getString(R.string.tap_to_start)
                    },
                )
                v.setTextColor(R.id.interval_label, color(if (hint) R.color.paused else R.color.watts_in_range))
                blinkOn = !blinkOn
                if (resumeShown) {
                    val (on, off) = if (karoo) R.drawable.bg_resume_karoo to R.drawable.bg_resume_karoo_alt else R.drawable.bg_resume to R.drawable.bg_resume_alt
                    setBg(v, R.id.btn_resume, if (blinkOn) on else off)
                }
            } else if (s.finished) {
                // Tap "Workout complete · Rate the ride" to rate.
                v.setOnClickPendingIntent(R.id.interval_label, rateIntent)
                v.setTextViewText(
                    R.id.interval_label,
                    listOfNotNull(context.getString(R.string.workout_complete), s.ratingSummary ?: context.getString(R.string.rate_prompt_short))
                        .joinToString(SEP),
                )
                v.setTextColor(R.id.interval_label, color(R.color.watts_in_range))
            } else {
                v.setTextViewText(R.id.interval_label, intervalLabel(s))
                // Full text colour (not the grey secondary one): readable in sunlight.
                v.setTextColor(R.id.interval_label, color(R.color.text))
            }
        }
        // Time left in the interval, with a minus so it reads as counting down.
        // Tap the clock: time left in the interval (−1:35, default) ↔ time in it so far (3:25).
        v.setTextViewText(
            R.id.time_left,
            clockText(
                if (s.waiting) {
                    s.currentStep?.let { formatClock(it.durationSec) } ?: "--:--"
                } else if (s.clockShowsElapsed) {
                    s.currentStep?.let { formatClock(s.elapsedInStepSec.coerceAtMost(it.durationSec)) } ?: "--:--"
                } else {
                    s.intervalRemainingSec?.let { "\u2212" + formatClock(it) } ?: "--:--"
                },
            ),
        )
        v.setOnClickPendingIntent(R.id.time_left, clockToggleIntent)
        applyClockFlash(v, s)
        val total = s.intervalTotalSec ?: 0
        val progress = if (total > 0) (s.elapsedInStepSec * 1000 / total).coerceIn(0, 1000) else 0
        v.setProgressBar(R.id.interval_progress, 1000, progress, false)

        // Tiles
        // Lap tile: tap to switch between the lap average and lap NP.
        setTileLabel(v, R.id.lap_avg_label, context.getString(if (s.lapShowsNp) R.string.np else R.string.lap_avg))
        v.setTextViewText(R.id.lap_avg, lapText)
        v.setOnClickPendingIntent(R.id.lap_tile, lapNpToggleIntent)
        v.setViewVisibility(R.id.lap_tile, if (lapHiddenForJump) View.GONE else View.VISIBLE)

        // Cadence tile: live rpm (or --), the step's target in the label, the number blue / green
        // / red below / in / above the target. Shown when there's a cadence sensor or a target.
        v.setViewVisibility(R.id.cad_tile, if (cadTileShown) View.VISIBLE else View.GONE)
        if (cadTileShown) {
            val step = s.currentStep
            // Classic: with a target the label takes turns, "Kadencja" then "85–90", each at the
            // tile-label size (a little smaller if the tile is too narrow).
            val cadLabel = if (karoo) {
                cadTileLabel(s) ?: step?.cadenceRange?.let { context.getString(R.string.cadence_target, it) } ?: context.getString(R.string.cadence)
            } else {
                (cadTileLabel(s)?.let { labelTurns()[it]?.get(labelFrame()) ?: it }
                    ?: step?.cadenceRange?.takeIf { labelFrame() == 1 } ?: context.getString(R.string.cadence)).also { t ->
                    val sp = fitSp(t, TILE_LABEL_SP, TILE_LABEL_MIN_SP, classicCellPx()) ?: TILE_LABEL_MIN_SP
                    v.setTextViewTextSize(R.id.cad_label, TypedValue.COMPLEX_UNIT_PX, sp * density * scale)
                }
            }
            v.setTextViewText(R.id.cad_label, cadLabel)
            v.setTextViewText(R.id.cad_value, cadText)
            v.setOnClickPendingIntent(R.id.cad_tile, cadTileIntent)
            // Against a target the whole tile takes a strong colour (its background is set after
            // the tile style, below) with white text: readable at a glance, in sunlight too.
            v.setTextColor(R.id.cad_value, if (cadState != null) filledInk(s) else color(R.color.text))
            v.setTextColor(R.id.cad_label, if (cadState != null) filledInk(s) else labelColor)
        }
        // A fixed-watts interval shows its watts (what ERG holds), never the tolerance band around them.
        val band = s.shownRange
        if (gaugeMode) {
            // Target (top row): the range, or the target when the step has no range.
            v.setTextViewText(
                R.id.target,
                if (band != null) "${band.first} – ${band.last}" else s.target?.toString() ?: "--",
            )
        } else {
            // Target tile: tap to switch between the target and the target range.
            // (Karoo native styling keeps the label "TARGET": "TARGET RANGE" doesn't fit at Karoo's
            // label size, and the value shows whether it's a range.)
            if (s.targetShowsRange && band != null) {
                setTileLabel(v, R.id.target_label, context.getString(if (karoo) R.string.target else R.string.target_range))
                v.setTextViewText(R.id.target, "${band.first}–${band.last}")
            } else {
                setTileLabel(v, R.id.target_label, context.getString(R.string.target))
                v.setTextViewText(R.id.target, s.target?.toString() ?: "--")
            }
            // The trainer holds this target in ERG.
            // The trainer holds this target in ERG; a changed intensity shows as "95%".
            val pct = if (s.intensityPct != 100) " ${s.intensityPct}%" else ""
            when {
                s.ergActive -> v.setTextViewText(R.id.target_label, context.getString(R.string.target_erg) + pct)
                pct.isNotEmpty() -> v.setTextViewText(R.id.target_label, context.getString(R.string.target) + pct)
            }
            v.setOnClickPendingIntent(R.id.target_tile, targetToggleIntent)
        }
        // Where a jump would land (being chosen or counting down): shown next to the target.
        val land = s.landStep
        if (land != null) {
            val next = "→ ${s.scaled(land.targetAt(0))}"
            v.setTextViewText(
                R.id.target_next,
                // The number in the text colour; only the arrow in the jump colour (Karoo purple, or blue).
                android.text.SpannableString(next).apply {
                    val arrow = color(if (karoo) R.color.karoo_purple else R.color.land)
                    setSpan(android.text.style.ForegroundColorSpan(arrow), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                },
            )
            v.setViewVisibility(R.id.target_next, View.VISIBLE)
        } else {
            v.setViewVisibility(R.id.target_next, View.GONE)
        }

        // Next up box / countdown box
        val jump = s.jumpStep
        if (s.countdown != null && jump != null) {
            v.setViewVisibility(R.id.next_box, View.GONE)
            v.setViewVisibility(R.id.countdown_box, View.VISIBLE)
            v.setViewVisibility(R.id.tiles_row, View.VISIBLE)
            v.setViewVisibility(R.id.confirm_row, View.GONE)
            v.setViewVisibility(R.id.move_cancelled, View.GONE)
            v.setTextViewText(R.id.countdown, s.countdown.toString())
            v.setTextViewText(R.id.countdown_value, summary(jump))
            // The box fills with its darker colour as the seconds run down.
            val total = WorkoutSession.COUNTDOWN_SECONDS
            v.setProgressBar(R.id.countdown_fill, 1000, ((total - s.countdown + 1) * 1000 / total).coerceIn(0, 1000), false)
        } else {
            v.setViewVisibility(R.id.next_box, View.VISIBLE)
            v.setViewVisibility(R.id.countdown_box, View.GONE)
            val choosing = s.selectTarget?.let { s.plan?.steps?.getOrNull(it) }
            val next = s.nextStep
            when {
                s.waiting -> {
                    // "First up" or, after ⏮ / ⏭, "Start at 3 / 16": the interval it starts with.
                    v.setTextViewText(
                        R.id.next_label,
                        if (s.stepIndex == 0) context.getString(R.string.first_up, s.stepCount) else context.getString(R.string.start_at, s.stepIndex + 1, s.stepCount),
                    )
                    v.setViewVisibility(R.id.next_label, View.VISIBLE)
                    v.setTextViewText(R.id.next_value, s.currentStep?.let { summary(it) } ?: "")
                    v.setTextColor(R.id.next_value, color(R.color.text))
                }
                s.finished && s.summary != null -> {
                    // Workout complete: its time and average power, NP and heart rate.
                    val sm = s.summary
                    v.setTextViewText(
                        R.id.next_label,
                        (listOf(context.getString(R.string.summary_label)) + listOfNotNull(sm.np?.let { "NP $it" }, sm.avgHr?.let { context.getString(R.string.bpm_value, it) })).joinToString(SEP),
                    )
                    v.setViewVisibility(R.id.next_label, View.VISIBLE)
                    // Heart rate drift: green under 5 % (the aerobic base held), orange above.
                    val drift = sm.driftPct?.let { context.getString(R.string.drift_value, String.format(java.util.Locale.forLanguageTag("pl"), "%.1f", it)) }
                    val line = listOfNotNull(formatClock(sm.timeSec), sm.avgPower?.let { "$it W" }, drift).joinToString(SEP)
                    v.setTextViewText(
                        R.id.next_value,
                        if (drift == null) {
                            line
                        } else {
                            android.text.SpannableString(line).apply {
                                val c = color(driftColor(sm.driftPct!!))
                                setSpan(android.text.style.ForegroundColorSpan(c), line.length - drift.length, line.length, 0)
                            }
                        },
                    )
                    v.setTextColor(R.id.next_value, color(R.color.text))
                }
                choosing != null -> {
                    // How far the jump goes, counted in intervals from where you are.
                    val distance = (s.selectTarget ?: s.stepIndex) - s.stepIndex
                    val label = when {
                        s.selectRestart -> context.getString(R.string.restarting_interval)
                        distance > 0 -> context.resources.getQuantityString(R.plurals.jumping_ahead, distance, distance)
                        else -> context.resources.getQuantityString(R.plurals.jumping_back, -distance, -distance)
                    }
                    v.setTextViewText(R.id.next_label, label)
                    v.setViewVisibility(R.id.next_label, View.VISIBLE)
                    v.setTextViewText(R.id.next_value, summary(choosing))
                    v.setTextColor(R.id.next_value, color(R.color.text))
                }
                next != null -> {
                    v.setTextViewText(R.id.next_label, withDetails(context.getString(R.string.next_up), next, karoo))
                    v.setViewVisibility(R.id.next_label, View.VISIBLE)
                    v.setTextViewText(R.id.next_value, summary(next))
                    v.setTextColor(R.id.next_value, color(R.color.text))
                }
                s.finishArmed -> {
                    v.setViewVisibility(R.id.next_label, View.GONE)
                    v.setTextViewText(R.id.next_value, context.getString(R.string.finish_confirm))
                    v.setTextColor(R.id.next_value, color(R.color.text))
                }
                else -> {
                    v.setViewVisibility(R.id.next_label, View.GONE)
                    v.setTextViewText(R.id.next_value, context.getString(R.string.next_last))
                    v.setTextColor(R.id.next_value, color(R.color.text_secondary))
                }
            }
            v.setViewVisibility(R.id.select_fill, View.GONE)
            // One 52 dp row: "Confirm move" + ✕ while choosing, "Move cancelled" for a moment after
            // its ✕, otherwise the Lap avg / Target tiles.
            val showConfirm = choosing != null
            val showCancelled = !showConfirm && s.moveCancelled
            v.setViewVisibility(R.id.confirm_row, if (showConfirm) View.VISIBLE else View.GONE)
            // Chosen with a remote button: the button fills and confirms itself.
            val left = s.autoConfirmLeft
            if (showConfirm && left != null) {
                val total = WorkoutSession.AUTO_CONFIRM_SECONDS
                v.setViewVisibility(R.id.confirm_fill, View.VISIBLE)
                v.setProgressBar(R.id.confirm_fill, 1000, (total - left + 1) * 1000 / total, false)
                v.setTextViewText(R.id.confirm_text, context.getString(R.string.confirming, left))
            } else {
                v.setViewVisibility(R.id.confirm_fill, View.GONE)
                v.setTextViewText(R.id.confirm_text, context.getString(R.string.confirm_move))
            }
            v.setViewVisibility(R.id.move_cancelled, if (showCancelled) View.VISIBLE else View.GONE)
            v.setViewVisibility(R.id.tiles_row, if (showConfirm || showCancelled) View.GONE else View.VISIBLE)
            // Buttons keep their space when hidden, so the text stays centred. While choosing,
            // both stay available so you can tap back and forth.
            // On the last interval ⏭ ends the workout (tap twice), until it's finished.
            v.setViewVisibility(R.id.btn_skip, if (s.hasNext || choosing != null || !s.finished) View.VISIBLE else View.INVISIBLE)
            v.setViewVisibility(R.id.btn_previous, View.VISIBLE)
        }
        // The skip button is grey and not tappable while the ride or workout is paused, so the play
        // button (Karoo's, or our resume button) is the one to press. Blue normally; with Karoo
        // native styling inverted (black in light mode, white in dark), so Karoo's yellow stays
        // for its own navigation (route pill, page arrows).
        val skipEnabled = !(ridePaused || s.workoutPaused)
        val skipBg = when {
            !skipEnabled -> R.drawable.bg_btn_skip_disabled
            karoo -> R.drawable.bg_btn_skip_inverted
            else -> R.drawable.bg_btn_skip
        }
        val skipFg = when {
            !skipEnabled -> R.color.skip_disabled_fg
            karoo -> R.color.bg
            else -> R.color.skip_fg
        }
        setBg(v, R.id.skip_bg, skipBg)
        v.setInt(R.id.skip_icon, "setColorFilter", color(skipFg))
        // Taps may or may not reach a data field on Karoo; the bonus actions (remote buttons) always work.
        v.setOnClickPendingIntent(R.id.btn_skip, if (skipEnabled) nextIntent else null)
        v.setOnClickPendingIntent(R.id.btn_previous, previousIntent)
        v.setOnClickPendingIntent(R.id.next_mid, if (s.waiting) pauseIntent else cancelSelectionIntent)
        v.setOnClickPendingIntent(R.id.countdown_box, jumpNowIntent)
        v.setOnClickPendingIntent(R.id.btn_confirm, confirmIntent)
        v.setOnClickPendingIntent(R.id.btn_confirm_x, cancelMoveIntent)
        v.setOnClickPendingIntent(R.id.move_cancelled, dismissCancelledIntent)

        applyTopRow(v, s, top, gaugeMode, karoo, free = false)
        if (s.waiting && s.ergConnected) showErgReady(v, s, top, gaugeMode, karoo)
        applyTileStyle(v, s, gaugeMode)
        if (cadTileShown && cadState != null) {
            setBg(v, R.id.cad_tile, when (cadState) { -1 -> R.drawable.bg_cad_under; 1 -> R.drawable.bg_cad_over; else -> R.drawable.bg_cad_in })
        }
        applyCustomTiles(v, s, leftShow, rightShow, gaugeMode, karoo, labelColor)
        // Tiles in their heart rate zone colour (Settings), whenever they show heart rate: the
        // gauge's HR tile, the number layouts' Target tile (heart rate there when the target moved
        // to the top row, or set so in Settings), and the left tile set to heart rate.
        fun hrOf(m: TileMetric?): Int? = when (m) {
            TileMetric.HEART_RATE -> s.heartRate
            TileMetric.LAP_HR -> s.lapHrAvg
            else -> null
        }
        if (gaugeMode) {
            if (top == TopRow.TARGET) hrOf(rightShow?.metric ?: TileMetric.HEART_RATE)?.let { applyHrZoneTile(v, s, it) }
        } else {
            val rightHr = if (rightShow == null) s.heartRate.takeIf { top == TopRow.TARGET } else hrOf(rightShow.metric)
            rightHr?.let { applyHrZoneTile(v, s, it, R.id.target_tile, R.id.target, R.id.target_label) }
        }
        hrOf(leftShow?.metric)?.let { applyHrZoneTile(v, s, it, R.id.lap_tile, R.id.lap_avg, R.id.lap_avg_label) }
        // Heart rate drift tiles filled by how it's going: blue under 0, green to 5 %, red above.
        if (leftShow?.metric == TileMetric.DRIFT) applyDriftTile(v, s, s.workoutDriftPct, R.id.lap_tile, R.id.lap_avg, R.id.lap_avg_label)
        if (rightShow?.metric == TileMetric.DRIFT) {
            if (gaugeMode) applyDriftTile(v, s, s.workoutDriftPct, R.id.hr_tile, R.id.hr, R.id.hr_label)
            else applyDriftTile(v, s, s.workoutDriftPct, R.id.target_tile, R.id.target, R.id.target_label)
        }
        if (lapState != null) {
            // Filled like the cadence tile, white text (after the custom tiles set their colours).
            setBg(v, R.id.lap_tile, when (lapState) { -1 -> R.drawable.bg_cad_under; 1 -> R.drawable.bg_cad_over; else -> R.drawable.bg_cad_in })
            v.setTextViewText(R.id.lap_avg, lapText)
            v.setTextColor(R.id.lap_avg, filledInk(s))
            v.setTextColor(R.id.lap_avg_label, filledInk(s))
        }
        if (tilesRowGone) v.setViewVisibility(R.id.tiles_row, View.GONE)

        // Chart
        val chartW = (config.viewSize.first - 16 * density).toInt()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            v.setViewLayoutHeight(R.id.chart, chartHeightPx.toFloat(), TypedValue.COMPLEX_UNIT_PX)
        }
        if (chartW > 0) v.setImageViewBitmap(R.id.chart, chart.render(s, chartW, chartHeightPx, scale))
        v.setOnClickPendingIntent(R.id.chart, chartIntent)

        return v
    }

    /**
     * What the top row shows. AUTO: heart rate above the big number, the target above the gauge.
     * Without a workout there's no target: the gauge's top row keeps the last lap, the number
     * layouts heart rate.
     */
    private fun topOf(s: ScreenState, gaugeMode: Boolean, free: Boolean): TopRow = when (s.topRow) {
        TopRow.AUTO -> if (gaugeMode) TopRow.TARGET else TopRow.HR
        TopRow.TARGET -> if (free && !gaugeMode) TopRow.HR else TopRow.TARGET
        else -> s.topRow
    }

    /** The target as the gauge's top row writes it: "161 – 189", or the single target. */
    private fun gaugeTargetText(s: ScreenState): String {
        val band = s.shownRange
        return if (band != null) "${band.first} – ${band.last}" else s.target?.toString() ?: "--"
    }

    /**
     * Puts heart rate, cadence or the target in the top row (Settings › Top row). What moves up
     * leaves its tile: with the target at the top of a number layout the Target tile shows heart
     * rate; with heart rate or cadence above the gauge, its HR tile shows the target. Cadence at
     * the top hides the cadence tile.
     */
    private fun applyTopRow(v: RemoteViews, s: ScreenState, top: TopRow, gaugeMode: Boolean, karoo: Boolean, free: Boolean) {
        val cad = s.cadence?.takeIf { it > 0 }?.toString() ?: "--"
        val hr = s.heartRate?.toString() ?: "--"
        if (!gaugeMode) {
            val heart = if (karoo) R.id.th_interval_karoo_10 else R.id.th_interval_7
            when (top) {
                TopRow.CADENCE -> {
                    v.setViewVisibility(heart, View.GONE)
                    v.setTextViewText(R.id.hr, "$cad rpm")
                }
                TopRow.TARGET -> if (!free) {
                    v.setViewVisibility(heart, View.GONE)
                    val land = s.landStep?.let { " \u2192 ${s.scaled(it.targetAt(0))}" } ?: ""
                    v.setTextViewText(R.id.hr, context.getString(R.string.target) + " " + gaugeTargetText(s) + land)
                    v.setTextViewText(R.id.target_label, context.getString(if (karoo) R.string.hr else R.string.heart_rate))
                    v.setTextViewText(R.id.target, hr)
                    v.setViewVisibility(R.id.target_next, View.GONE)
                }
                else -> Unit
            }
            return
        }
        // Gauge layouts: the top row is the target block.
        if (top == TopRow.TARGET) return
        v.setViewVisibility(R.id.target_block, View.VISIBLE)
        v.setTextViewText(R.id.target_label, context.getString(if (top == TopRow.CADENCE) R.string.cadence else R.string.heart_rate))
        v.setTextViewText(R.id.target, if (top == TopRow.CADENCE) cad else hr)
        v.setViewVisibility(R.id.target_next, View.GONE)
        if (!free) {
            // The HR tile shows the target instead.
            v.setViewVisibility(if (karoo) R.id.th_interval_gauge_karoo_3 else R.id.th_interval_gauge_1, View.GONE)
            v.setTextViewText(R.id.hr_label, context.getString(R.string.target))
            v.setTextViewText(R.id.hr, gaugeTargetText(s))
        }
    }

    /**
     * Before START with the trainer connected: "● ERG gotowy" (green) as the label of wherever the
     * target shows, since that's what the trainer will hold from START.
     */
    private fun showErgReady(v: RemoteViews, s: ScreenState, top: TopRow, gaugeMode: Boolean, karoo: Boolean) {
        val pct = if (s.intensityPct != 100) " ${s.intensityPct}%" else ""
        val label = context.getString(R.string.erg_ready) + pct
        if (gaugeMode && karoo && top == TopRow.TARGET) {
            // Karoo-style gauge: the top row has no label, so it goes in front of the target.
            v.setTextViewText(R.id.target, "$label · ${gaugeTargetText(s)}")
            return
        }
        val id = when {
            // Gauge layouts: the target is in the top row, or in the HR tile when something else is up there.
            gaugeMode -> if (top == TopRow.TARGET) R.id.target_label else R.id.hr_label
            // Number layouts: the Target tile, unless the target moved to the top row.
            top == TopRow.TARGET -> return
            else -> R.id.target_label
        }
        v.setTextViewText(id, label)
        v.setTextColor(id, color(R.color.watts_in_range))
    }

    /** What a tile set in Settings shows now; [HIDDEN] for a tile switched off. */
    private class TileShow(val metric: TileMetric?, val label: String, val value: String) {
        companion object {
            val HIDDEN = TileShow(null, "", "")
        }
    }

    /** A tile set in Settings: null when it never was (it works as before). */
    private fun tileShow(s: ScreenState, list: List<TileMetric>?, index: Int, karoo: Boolean): TileShow? {
        if (list == null) return null
        if (list.isEmpty()) return TileShow.HIDDEN
        val m = list[Math.floorMod(index, list.size)]
        return TileShow(m, metricLabel(s, m, karoo), metricValue(s, m))
    }

    private fun metricValue(s: ScreenState, m: TileMetric): String = when (m) {
        TileMetric.LAP_AVG -> s.lapAvg?.toString()
        TileMetric.LAP_NP -> s.lapNp?.toString()
        TileMetric.RIDE_AVG -> s.rideAvgPower?.toString()
        TileMetric.TARGET -> s.target?.toString()
        TileMetric.TARGET_RANGE -> s.shownRange?.let { "${it.first}\u2013${it.last}" } ?: s.target?.toString()
        TileMetric.HEART_RATE -> s.heartRate?.toString()
        // The interval's average: the workout marks a Karoo lap at each interval.
        TileMetric.LAP_HR -> s.lapHrAvg?.toString()
        TileMetric.DRIFT -> s.workoutDriftPct?.let(::formatDrift)
        TileMetric.CADENCE -> s.cadence?.takeIf { it > 0 }?.toString()
        TileMetric.CALORIES -> s.calories?.toString()
        TileMetric.SPEED -> s.speedMs?.let { String.format(java.util.Locale.forLanguageTag("pl"), "%.1f", it * if (s.imperial) 2.236936 else 3.6) }
    } ?: "--"

    private fun metricLabel(s: ScreenState, m: TileMetric, karoo: Boolean): String {
        if (m.isTarget) {
            // The trainer holds this target in ERG; a changed intensity shows as "95%".
            val pct = if (s.intensityPct != 100) " ${s.intensityPct}%" else ""
            return when {
                s.waiting && s.ergConnected -> context.getString(R.string.erg_ready) + pct
                s.ergActive -> context.getString(R.string.target_erg) + pct
                // Karoo style: "ZAKRES CELU" doesn't fit at its label size; the value shows it's a range.
                m == TileMetric.TARGET_RANGE && karoo -> context.getString(R.string.target) + pct
                else -> context.getString(m.label) + pct
            }
        }
        return when (m) {
            TileMetric.SPEED -> if (s.imperial) "mph" else "km/h"
            TileMetric.CALORIES -> "kcal"
            else -> context.getString(m.label)
        }
    }

    /** Puts the tiles set in Settings in place of what the layout shows there (or leaves them out). */
    private fun applyCustomTiles(v: RemoteViews, s: ScreenState, left: TileShow?, right: TileShow?, gaugeMode: Boolean, karoo: Boolean, labelColor: Int) {
        fun labelColorFor(t: TileShow) = if (t.metric?.isTarget == true && s.waiting && s.ergConnected) color(R.color.watts_in_range) else labelColor
        left?.let { t ->
            val m = t.metric
            if (m == null) {
                v.setViewVisibility(R.id.lap_tile, View.GONE)
            } else {
                setTileLabel(v, R.id.lap_avg_label, t.label)
                v.setTextColor(R.id.lap_avg_label, labelColorFor(t))
                v.setTextViewText(R.id.lap_avg, t.value)
                v.setOnClickPendingIntent(R.id.lap_tile, leftTileIntent)
                // The lap icon only over power numbers
                if (karoo) v.setViewVisibility(R.id.icon_lap, if (m == TileMetric.LAP_AVG || m == TileMetric.LAP_NP || m == TileMetric.RIDE_AVG) View.VISIBLE else View.GONE)
            }
        }
        right?.let { t ->
            val m = t.metric
            val tile = if (gaugeMode) R.id.hr_tile else R.id.target_tile
            if (m == null) {
                v.setViewVisibility(tile, View.GONE)
                return@let
            }
            val labelId = if (gaugeMode) R.id.hr_label else R.id.target_label
            val valueId = if (gaugeMode) R.id.hr else R.id.target
            v.setViewVisibility(tile, View.VISIBLE)
            setTileLabel(v, labelId, t.label)
            v.setTextColor(labelId, labelColorFor(t))
            v.setTextViewText(valueId, t.value)
            v.setOnClickPendingIntent(tile, rightTileIntent)
            if (gaugeMode) {
                v.setViewVisibility(if (karoo) R.id.th_interval_gauge_karoo_3 else R.id.th_interval_gauge_1, if (m == TileMetric.HEART_RATE) View.VISIBLE else View.GONE)
            } else {
                if (karoo) v.setViewVisibility(R.id.icon_target, if (m.isTarget) View.VISIBLE else View.GONE)
                // Where a jump would land shows next to the target only.
                if (!m.isTarget) v.setViewVisibility(R.id.target_next, View.GONE)
            }
        }
    }

    /** One ⓘ tile: its label, value, and fill colour (a colour resource; null: the usual tile). */
    private class InfoTile(val label: Int, val value: String?, val fill: Int? = null)

    /** Settings › Kolory stref w ⓘ: the fill of a heart rate tile (its zone), or null. */
    private fun hrFill(s: ScreenState, hr: Int?): Int? {
        if (!s.infoZoneColors) return null
        val zone = s.zoneOf(hr?.takeIf { it > 0 }) ?: return null
        return s.zonePalette.fills[s.zonePalette.hrIndex(zone)]
    }

    /** Settings › Kolory stref w ⓘ: the fill of a power tile (its Karoo power zone), or null. */
    private fun powerFill(s: ScreenState, watts: Int?): Int? {
        if (!s.infoZoneColors) return null
        val w = watts?.takeIf { it > 0 } ?: return null
        return s.zonePalette.fills[powerZoneIndex(w, s.powerZones, s.profileFtp)]
    }

    private fun ifText(v: Double?): String? = v?.let { String.format(java.util.Locale.forLanguageTag("pl"), "%.2f", it) }

    /**
     * ⓘ during a workout: the whole workout so far, one picture: its name, where you are and how
     * long it is, then twelve tiles: time so far, time left, average power, NP, average heart rate
     * and cadence, calories, max power, TSS, IF, heart rate drift and the lap's heart rate.
     * ✕ in the top right; a tap anywhere closes it.
     */
    private fun renderWorkoutInfo(s: ScreenState, plan: WorkoutPlan): RemoteViews {
        val live = s.live
        val ftp = s.ftp
        val np = live?.np
        val iF = if (np != null && ftp != null && ftp > 0) np.toDouble() / ftp else null
        val tss = if (iF != null && live != null && ftp != null && np != null) (live.timeSec * np * iF / (ftp * 3600.0) * 100).toInt() else null
        val tiles = listOf(
            InfoTile(R.string.info_time, live?.timeSec?.let(::formatClock)),
            InfoTile(R.string.info_left, s.workoutRemainingSec?.let(::formatClock)),
            InfoTile(R.string.info_avg_power, live?.avgPower?.toString(), powerFill(s, live?.avgPower)),
            InfoTile(R.string.info_np, np?.toString(), powerFill(s, np)),
            InfoTile(R.string.info_avg_hr, live?.avgHr?.toString(), hrFill(s, live?.avgHr)),
            InfoTile(R.string.info_avg_cadence, live?.avgCadence?.toString()),
            InfoTile(R.string.info_calories, live?.calories?.toString()),
            InfoTile(R.string.info_max_power, live?.maxPower?.toString(), powerFill(s, live?.maxPower)),
            InfoTile(R.string.info_tss, tss?.toString()),
            InfoTile(R.string.info_if, ifText(iF)),
            InfoTile(R.string.info_drift, live?.driftPct?.let(::formatDrift), live?.driftPct?.let { d -> driftColor(d) }),
            InfoTile(R.string.info_lap_hr, s.lapHrAvg?.toString(), hrFill(s, s.lapHrAvg)),
        )
        val sub = context.getString(R.string.info_where, s.stepIndex + 1, s.stepCount, formatClock(plan.totalSec))
        return renderInfo(s, plan.name, sub, tiles, tapIntent = infoIntent)
    }

    /**
     * ⓘ without a workout (or after it): the current lap, from the Karoo's lap data; a tap on
     * the panel switches to the whole ride and back, ✕ closes it.
     */
    private fun renderRideInfo(s: ScreenState): RemoteViews {
        val lapLabel = s.lapNumber?.let { context.getString(R.string.lap_number, it) } ?: context.getString(R.string.info_lap)
        val ftp = s.profileFtp
        val tiles: List<InfoTile>
        val title: String
        val sub: String
        if (s.infoShowsRide) {
            title = context.getString(R.string.info_whole_ride)
            sub = context.getString(R.string.info_tap_for, lapLabel.lowercase())
            tiles = listOf(
                InfoTile(R.string.info_ride_time, s.rideTimeSec?.let(::formatClock)),
                InfoTile(R.string.info_lap_time, s.lapTimeSec?.let(::formatClock)),
                InfoTile(R.string.info_avg_power, s.rideAvgPower?.toString(), powerFill(s, s.rideAvgPower)),
                InfoTile(R.string.info_np, s.rideNp?.toString(), powerFill(s, s.rideNp)),
                InfoTile(R.string.info_avg_hr, s.rideAvgHr?.toString(), hrFill(s, s.rideAvgHr)),
                InfoTile(R.string.info_avg_cadence, s.rideCadence?.toString()),
                InfoTile(R.string.info_calories, s.calories?.toString()),
                InfoTile(R.string.info_max_power, s.rideMaxPower?.takeIf { it > 0 }?.toString(), powerFill(s, s.rideMaxPower)),
                InfoTile(R.string.info_tss, s.rideTss?.toString()),
                InfoTile(R.string.info_if, ifText(s.rideIf)),
                InfoTile(R.string.info_drift, s.rideDriftPct?.let(::formatDrift), s.rideDriftPct?.let { d -> driftColor(d) }),
                InfoTile(R.string.info_max_hr, s.rideMaxHr?.takeIf { it > 0 }?.toString(), hrFill(s, s.rideMaxHr)),
            )
        } else {
            title = lapLabel
            sub = context.getString(R.string.info_tap_for, context.getString(R.string.info_whole_ride).lowercase())
            val np = s.freeLapNp
            val time = s.lapTimeSec
            val iF = if (np != null && ftp != null && ftp > 0) np.toDouble() / ftp else null
            val tss = if (iF != null && time != null && ftp != null && np != null) (time * np * iF / (ftp * 3600.0) * 100).toInt() else null
            val lapCalories = s.calories?.let { now -> s.lapCaloriesStart?.let { (now - it).coerceAtLeast(0) } }
            tiles = listOf(
                InfoTile(R.string.info_lap_time, time?.let(::formatClock)),
                InfoTile(R.string.info_ride_time, s.rideTimeSec?.let(::formatClock)),
                InfoTile(R.string.info_avg_power, s.lapPowerAvg?.toString(), powerFill(s, s.lapPowerAvg)),
                InfoTile(R.string.info_np, np?.toString(), powerFill(s, np)),
                InfoTile(R.string.info_avg_hr, s.lapHrAvg?.toString(), hrFill(s, s.lapHrAvg)),
                InfoTile(R.string.info_avg_cadence, s.lapCadence?.toString()),
                InfoTile(R.string.info_calories, lapCalories?.toString()),
                InfoTile(R.string.info_max_power, s.lapMaxPower?.takeIf { it > 0 }?.toString(), powerFill(s, s.lapMaxPower)),
                InfoTile(R.string.info_tss, tss?.toString()),
                InfoTile(R.string.info_if, ifText(iF)),
                InfoTile(R.string.info_drift, s.lapDriftPct?.let(::formatDrift), s.lapDriftPct?.let { d -> driftColor(d) }),
                InfoTile(R.string.info_max_hr, s.lapMaxHr?.takeIf { it > 0 }?.toString(), hrFill(s, s.lapMaxHr)),
            )
        }
        return renderInfo(s, title, sub, tiles, tapIntent = infoScopeIntent)
    }

    /**
     * ⓘ: a title, a line under it, and two columns of tiles. ✕ closes it; a tap elsewhere does
     * [tapIntent] (closes it too during a workout, switches lap / whole ride without one).
     */
    private fun renderInfo(s: ScreenState, title: String, subtitle: String, tiles: List<InfoTile>, tapIntent: PendingIntent): RemoteViews {
        val layout = R.layout.field_info
        val v = RemoteViews(context.packageName, layout)
        applyAppearance(v, layout)
        val (w, h) = config.viewSize
        v.setOnClickPendingIntent(R.id.info_img, tapIntent)
        v.setOnClickPendingIntent(R.id.info_close, infoIntent)
        v.setContentDescription(R.id.info_close, context.getString(R.string.cd_close))
        if (w <= 0 || h <= 0) return v
        val k = density * scale
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val ink = color(R.color.text)
        val pad = 8 * k
        // ✕: a rounded square in the text colour, the cross in the page colour
        val btn = 34 * k
        val bx = w - pad - btn
        val by = pad
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.color = ink
        c.drawRoundRect(bx, by, bx + btn, by + btn, 7 * k, 7 * k, p)
        p.style = android.graphics.Paint.Style.STROKE
        p.strokeCap = android.graphics.Paint.Cap.ROUND
        p.strokeWidth = 3 * k
        p.color = color(R.color.bg)
        val mx = bx + btn / 2
        val my = by + btn / 2
        val xk = 8 * k
        c.drawLine(mx - xk, my - xk, mx + xk, my + xk, p)
        c.drawLine(mx + xk, my - xk, mx - xk, my + xk, p)
        // Title and where you are
        val titleP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = 17 * k
            color = ink
        }
        val subP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11 * k
            color = color(R.color.text_secondary)
        }
        val room = bx - 6 * k - pad
        fun cut(t: String, paint: android.graphics.Paint): String {
            if (paint.measureText(t) <= room) return t
            var e = t
            while (e.length > 1 && paint.measureText("$e\u2026") > room) e = e.dropLast(1)
            return "$e\u2026"
        }
        c.drawText(cut(title, titleP), pad, by + 15 * k, titleP)
        c.drawText(cut(subtitle, subP), pad, by + 31 * k, subP)
        // The tiles: two columns, filling what's left of the field
        val rows = (tiles.size + 1) / 2
        val gap = 4 * k
        val top = by + btn + 8 * k
        val tileW = (w - 2 * pad - gap) / 2f
        val tileH = ((h - top - pad - (rows - 1) * gap) / rows.toFloat()).coerceIn(20 * k, 64 * k)
        val tileFill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            if (s.tileOutline) {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1 * k
                color = color(R.color.text_secondary)
            } else {
                color = color(if (s.karooStyle) R.color.tile_tonal else R.color.tile)
            }
        }
        val labelP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 10.5f * k
            color = color(if (s.karooStyle) R.color.text else R.color.text_secondary)
            typeface = if (s.karooStyle) Typeface.create("sans-serif-condensed", Typeface.NORMAL) else Typeface.DEFAULT
        }
        val valueP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            typeface = if (s.karooStyle) Typeface.create("sans-serif", Typeface.NORMAL) else Typeface.DEFAULT_BOLD
        }
        tiles.forEachIndexed { i, t ->
            val tx = pad + (i % 2) * (tileW + gap)
            val ty = top + (i / 2) * (tileH + gap)
            // A tile with a fill (zone colour, drift): that colour, white or black text on it.
            val fill = t.fill
            if (fill != null) {
                val f = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = color(fill) }
                c.drawRoundRect(tx, ty, tx + tileW, ty + tileH, 6 * k, 6 * k, f)
            } else {
                c.drawRoundRect(tx, ty, tx + tileW, ty + tileH, 6 * k, 6 * k, tileFill)
            }
            val ink0 = valueP.color
            val label0 = labelP.color
            if (fill != null) {
                val on = inkOn(s, fill)
                valueP.color = on
                labelP.color = on
            }
            val text = context.getString(t.label).let { if (s.karooStyle) it.uppercase() else it }
            c.drawText(text, tx + 6 * k, ty + 13 * k, labelP)
            val valueText = t.value ?: "--"
            // A time of an hour or more: "1:07" big, ":48" small (the seconds matter least).
            val split = splitLongClock(valueText)
            fun width(): Float = if (split == null) valueP.measureText(valueText) else {
                val big = valueP.measureText(split.first)
                val ts = valueP.textSize
                valueP.textSize = ts * CLOCK_SECONDS_SCALE
                val small = valueP.measureText(split.second)
                valueP.textSize = ts
                big + small
            }
            // As big as the tile allows, up to 26sp
            var sz = minOf(26 * k, tileH - 18 * k)
            valueP.textSize = sz
            while (sz > 10 * k && width() > tileW - 12 * k) {
                sz -= 1 * k
                valueP.textSize = sz
            }
            if (split == null) {
                c.drawText(valueText, tx + 6 * k, ty + tileH - 6 * k, valueP)
            } else {
                c.drawText(split.first, tx + 6 * k, ty + tileH - 6 * k, valueP)
                val bigW = valueP.measureText(split.first)
                valueP.textSize = sz * CLOCK_SECONDS_SCALE
                c.drawText(split.second, tx + 6 * k + bigW, ty + tileH - 6 * k, valueP)
                valueP.textSize = sz
            }
            valueP.color = ink0
            labelP.color = label0
        }
        v.setImageViewBitmap(R.id.info_img, bmp)
        return v
    }

    /** Settings › Tiles: outline instead of the grey fill (Lap avg, Target or HR, Cadence). */
    private fun applyTileStyle(v: RemoteViews, s: ScreenState, gaugeMode: Boolean) {
        if (!s.tileOutline) return
        val tiles = listOf(R.id.lap_tile, R.id.cad_tile, if (gaugeMode) R.id.hr_tile else R.id.target_tile)
        tiles.forEach { setBg(v, it, R.drawable.bg_outline) }
    }

    /** [NEAR]: just outside the range, within Settings › Żółta strefa (amber). */
    private enum class RangeState { UNDER, NEAR, IN, OVER }

    /**
     * Where 3 s power sits against the target range, or null when the colours shouldn't show:
     * workout or ride paused, workout finished, or no power or target.
     */
    private fun rangeState(s: ScreenState): RangeState? {
        if (s.finished || s.workoutPaused || s.paused || s.waiting) return null
        val p = s.power3s ?: return null
        val range = s.targetRange ?: return null
        val near = s.nearRangeWatts.coerceAtLeast(0)
        return when {
            p < range.first -> if (range.first - p <= near) RangeState.NEAR else RangeState.UNDER
            p > range.last -> if (p - range.last <= near) RangeState.NEAR else RangeState.OVER
            else -> RangeState.IN
        }
    }

    /**
     * Free ride (no workout loaded), on the same layout as a workout so the top half doesn't
     * change: watts (number or gauge, as chosen), "Lap 3" with the lap time where the interval
     * and its clock are, and the tiles (lap avg / NP, Last lap or HR, cadence once it reports).
     * The next box and the workout profile make way for the ride's power chart, coloured by the
     * Karoo's power zones; tap it for the span. The gauge layouts show the last lap up top.
     */
    private fun renderFreeRide(s: ScreenState): RemoteViews {
        // Tap the top row: cadence, speed or heart rate as the big number (on the number layout,
        // the gauge being for watts), the watts moving up to the top row.
        val focus = s.freeFocus
        val gaugeMode = s.wattsMode == WattsMode.GAUGE && focus == FreeFocus.POWER
        val karoo = s.karooStyle
        val layout = when {
            gaugeMode && karoo -> R.layout.field_interval_gauge_karoo
            gaugeMode -> R.layout.field_interval_gauge
            karoo -> R.layout.field_interval_karoo
            else -> R.layout.field_interval
        }
        val v = RemoteViews(context.packageName, layout)
        applyAppearance(v, layout)
        val cadence = s.cadence?.takeIf { it > 0 }
        if (cadence != null) freeCadSeen = true
        val lastLapTime = s.lastLapTimeSec?.takeIf { it > 0 }
        // Power tile: lap avg → lap NP → ride avg → ride NP → ride IF → ride TSS;
        // HR tile (gauge): now → lap avg → ride avg.
        lapText = when (s.freePowerTile) {
            1 -> s.freeLapNp?.toString()
            2 -> s.rideAvgPower?.toString()
            3 -> s.rideNp?.toString()
            4 -> s.rideIf?.let { String.format(java.util.Locale.forLanguageTag("pl"), "%.2f", it) }
            5 -> s.rideTss?.toString()
            6 -> s.rideDriftPct?.let(::formatDrift)
            else -> s.lapPowerAvg?.toString()
        } ?: "--"
        targetText = s.lastLapPowerAvg?.takeIf { lastLapTime != null }?.toString() ?: "--"
        val freeHr = when (s.freeHrTile) {
            1 -> s.lapHrAvg
            2 -> s.rideAvgHr
            3 -> null
            else -> s.heartRate
        }
        hrText = if (s.freeHrTile == 3) s.rideDriftPct?.let(::formatDrift) ?: "--" else freeHr?.toString() ?: "--"
        freeHrShown = freeHr
        cadText = when (s.cadTile) {
            1 -> s.lapCadence
            2 -> s.rideCadence
            else -> cadence
        }?.toString() ?: "--"
        cadTileShown = freeCadSeen
        val top = topOf(s, gaugeMode, free = true)
        if (top == TopRow.CADENCE) cadTileShown = false
        // The classic layouts' Target tile has nothing to show without a workout: hidden, so the
        // tiles are one fewer (the gauge layouts' tiles are Lap avg, HR and Cadence).
        lapHiddenForJump = !gaugeMode
        // The tiles set in Settings are the workout's; free ride keeps its own.
        leftTileGone = false
        rightTileGone = false
        intensityPct = 100
        applyTextSizes(v, gaugeMode, karoo)

        v.setViewVisibility(R.id.content, View.VISIBLE)
        v.setViewVisibility(R.id.btn_settings, View.VISIBLE)
        v.setOnClickPendingIntent(R.id.btn_settings, settingsIntent)
        // Nothing to pause without a workout (the corner keeps its space).
        v.setViewVisibility(R.id.btn_pause, View.INVISIBLE)
        v.setViewVisibility(R.id.btn_resume, View.GONE)
        // ⓘ: the whole ride so far
        v.setViewVisibility(R.id.btn_info, View.VISIBLE)
        v.setInt(R.id.btn_info_icon, "setColorFilter", color(R.color.text))
        v.setInt(R.id.btn_info_icon, "setImageAlpha", ICON_ALPHA)
        v.setOnClickPendingIntent(R.id.btn_info, infoIntent)

        // Watts in the colour of the Karoo power zone they're in, like the range colours in a
        // workout: tap cycles plain, coloured number, coloured background, both, and the gauge.
        val zone = s.power3s?.takeIf { it > 0 && !s.paused }?.let { powerZoneIndex(it, s.powerZones, s.profileFtp) }
        // The zone's name only with zones or an FTP to place the watts in.
        val zoneNamed = zone.takeIf { s.powerZones.size >= 2 || (s.profileFtp ?: 0) > 0 }
        val zoneText = zone?.let { ZonePalette.current.texts[it] }
        // Zone colours belong to the watts: none while the big number shows something else.
        val zoneShown = zone.takeIf { focus == FreeFocus.POWER }
        val wattsColor = if (s.wattsMode.colorsText && zoneText != null && zoneShown != null) zoneText else R.color.text
        if (gaugeMode) {
            // No target band without a workout: the arc shows the 6 power zones, the zone you're in
            // drawn wide with the needle in it, its name above the number, which takes the zone colour.
            val gaugeW = (config.viewSize.first - 16 * density).toInt()
            if (gaugeW > 0) {
                val label = zoneNamed?.let { zoneName(it) }
                v.setImageViewBitmap(R.id.gauge, gauge.renderZones(gaugeW, gaugeHeightPx(karoo, s.navigating), s.power3s, s.powerZones, s.profileFtp, color(zoneText ?: R.color.text), karoo, label))
            }
        } else {
            v.setTextViewText(R.id.watts, freeBigText(s, focus))
            v.setTextColor(R.id.watts, color(wattsColor))
            applyZoneBadge(v, s, focus, zoneNamed)
        }
        val upperBg = if (s.wattsMode.colorsBackground && zoneShown != null) {
            ZonePalette.current.backgrounds[zoneShown]
        } else {
            0
        }
        if (upperBg != 0) setBg(v, R.id.upper, upperBg) else v.setInt(R.id.upper, "setBackgroundResource", 0)
        // Tap the watts for how they're coloured; with something else big, a tap goes on to the next.
        v.setOnClickPendingIntent(if (gaugeMode) R.id.gauge else R.id.watts, if (focus == FreeFocus.POWER) wattsColorIntent else freeFocusIntent)
        val labelColor = color(if (upperBg != 0 || karoo) R.color.text else R.color.text_secondary)
        v.setTextColor(R.id.lap_avg_label, labelColor)
        v.setTextColor(if (gaugeMode) R.id.hr_label else R.id.target_label, labelColor)
        if (karoo) {
            val icons = if (gaugeMode) listOf(R.id.icon_timer, R.id.icon_lap, R.id.icon_bolt)
            else listOf(R.id.icon_timer, R.id.icon_lap, R.id.icon_bolt, R.id.icon_target)
            icons.forEach { v.setInt(it, "setColorFilter", color(R.color.karoo_green)) }
        }
        // Top HR (classic) shows the heart rate now; the gauge's HR tile goes through its values.
        v.setTextViewText(R.id.hr, if (gaugeMode) hrText else s.heartRate?.toString() ?: "--")
        if (gaugeMode) {
            setTileLabel(
                v,
                R.id.hr_label,
                context.getString(
                    when (s.freeHrTile) {
                        1 -> R.string.lap_hr
                        2 -> R.string.ride_hr
                        3 -> R.string.drift
                        else -> R.string.hr
                    },
                ),
            )
            v.setOnClickPendingIntent(R.id.hr_tile, freeHrIntent)
        }

        // "Lap 3" and the lap time where the interval and its clock are; "Paused" while paused.
        if (s.paused) {
            v.setViewVisibility(R.id.interval_label, View.GONE)
            v.setViewVisibility(R.id.paused_box, View.VISIBLE)
            if (karoo) v.setViewVisibility(R.id.icon_timer, View.GONE)
            if (karoo) v.setViewVisibility(R.id.paused_spacer, View.VISIBLE)
            v.setTextViewText(R.id.paused_text, context.getString(R.string.paused))
            blinkOn = !blinkOn
            v.setInt(R.id.paused_icon, "setImageAlpha", if (blinkOn) 255 else 70)
        } else {
            v.setViewVisibility(R.id.interval_label, View.VISIBLE)
            v.setViewVisibility(R.id.paused_box, View.GONE)
            if (karoo) v.setViewVisibility(R.id.icon_timer, View.VISIBLE)
            if (karoo) v.setViewVisibility(R.id.paused_spacer, View.GONE)
            // "Okrążenie 3" (or "Czas jazdy" with the ride's clock); after a finished workout with
            // its rating ("· RPE 7 · Dobrze" or "· dotknij, by ocenić"), tap to rate.
            val clockLabel = if (s.freeClockShowsRide) context.getString(R.string.ride_time) else s.lapNumber?.let { context.getString(R.string.lap_number, it) }
            val done = s.plan != null && s.finished
            val label = if (done) listOfNotNull(clockLabel, s.ratingSummary ?: context.getString(R.string.rate_prompt_short)).joinToString(SEP) else clockLabel ?: ""
            v.setTextViewText(R.id.interval_label, label)
            v.setTextColor(R.id.interval_label, color(if (done && s.ratingSummary == null) R.color.watts_in_range else if (karoo) R.color.text else R.color.text_secondary))
            if (done) v.setOnClickPendingIntent(R.id.interval_label, rateIntent)
        }
        // Tap the clock: the lap's time ↔ the ride's time.
        v.setTextViewText(R.id.time_left, clockText((if (s.freeClockShowsRide) s.rideTimeSec else s.lapTimeSec)?.let(::formatClock) ?: "--:--"))
        v.setOnClickPendingIntent(R.id.time_left, freeClockIntent)
        // No interval to fill: the bar keeps its space so the tiles stay where they are.
        v.setViewVisibility(R.id.interval_progress, View.INVISIBLE)

        // Tiles: lap avg / NP (tap), cadence once it reports.
        v.setViewVisibility(R.id.tiles_row, View.VISIBLE)
        v.setViewVisibility(R.id.confirm_row, View.GONE)
        v.setViewVisibility(R.id.move_cancelled, View.GONE)
        setTileLabel(
            v,
            R.id.lap_avg_label,
            context.getString(
                when (s.freePowerTile) {
                    1 -> R.string.np
                    2 -> R.string.ride_avg
                    3 -> R.string.ride_np
                    4 -> R.string.ride_if
                    5 -> R.string.ride_tss
                    6 -> R.string.drift
                    else -> R.string.lap_avg
                },
            ),
        )
        v.setTextViewText(R.id.lap_avg, lapText)
        v.setOnClickPendingIntent(R.id.lap_tile, freePowerIntent)
        v.setViewVisibility(R.id.lap_tile, View.VISIBLE)
        v.setViewVisibility(R.id.cad_tile, if (cadTileShown) View.VISIBLE else View.GONE)
        if (cadTileShown) {
            // Sized to fit the narrow third tile, like the workout's ("Kaden…" was cut off).
            setTileLabel(v, R.id.cad_label, cadTileLabel(s) ?: context.getString(R.string.cadence))
            v.setTextViewText(R.id.cad_value, cadText)
            v.setOnClickPendingIntent(R.id.cad_tile, cadTileIntent)
            v.setTextColor(R.id.cad_value, color(R.color.text))
            v.setTextColor(R.id.cad_label, labelColor)
        }
        v.setViewVisibility(R.id.target_next, View.GONE)
        if (gaugeMode) {
            // Top row: the last lap, hidden until the first lap ends or when switched off
            // (Settings). "Poprz. okr." stays; beside it its time, power, heart rate and cadence
            // take turns, 2 s each (one at a time fits between the gear / ⓘ and the pause corner).
            val turns = if (lastLapTime == null) emptyList() else listOfNotNull(
                formatClock(lastLapTime),
                s.lastLapPowerAvg?.takeIf { it > 0 }?.let { "$it W" },
                s.lastLapHrAvg?.takeIf { it > 0 }?.let { "$it bpm" },
                s.lastLapCadence?.takeIf { it > 0 }?.let { "$it rpm" },
            )
            val showLast = turns.isNotEmpty() && s.freeLastLap
            // Kept on screen (empty) when there's no last lap to show, so a tap there still swaps
            // the big number (an invisible view takes no taps).
            v.setViewVisibility(R.id.target_block, View.VISIBLE)
            // Right edge of the field (132 dp / 8 dp: no pause button without a workout): one line, the
            // short label and a slightly smaller value, so it fits the Karoo's narrow screen.
            v.setViewPadding(R.id.target_block, (132 * density).toInt(), 0, (8 * density).toInt(), 0)
            v.setInt(R.id.target_label, "setMaxLines", 1)
            v.setInt(R.id.target, "setMaxLines", 1)
            v.setTextViewTextSize(R.id.target, TypedValue.COMPLEX_UNIT_PX, LAST_LAP_VALUE_SP * density * scale)
            v.setTextViewText(R.id.target_label, if (showLast) context.getString(R.string.last_lap_short) else "")
            val turn = if (!showLast) "" else turns[((SystemClock.elapsedRealtime() / LAST_LAP_TURN_MS) % turns.size).toInt()]
            v.setTextViewText(R.id.target, turn)
        } else {
            v.setViewVisibility(R.id.target_tile, View.GONE)
        }

        applyTopRow(v, s, top, gaugeMode, karoo, free = true)
        if (focus != FreeFocus.POWER) {
            // The big number shows something else: the watts take its place in the top row.
            v.setViewVisibility(if (karoo) R.id.th_interval_karoo_10 else R.id.th_interval_7, View.GONE)
            v.setTextViewText(R.id.hr, "${s.power3s?.toString() ?: "--"} W")
        }
        // Tap the top row: the next metric as the big number (power → cadence → speed → HR).
        v.setOnClickPendingIntent(if (gaugeMode) R.id.target_block else R.id.top_value, freeFocusIntent)
        applyTileStyle(v, s, gaugeMode)
        if (gaugeMode) applyHrZoneTile(v, s, freeHrShown)
        // The ride's heart rate drift, when the power or HR tile shows it.
        if (s.freePowerTile == 6) applyDriftTile(v, s, s.rideDriftPct, R.id.lap_tile, R.id.lap_avg, R.id.lap_avg_label)
        if (gaugeMode && s.freeHrTile == 3) applyDriftTile(v, s, s.rideDriftPct, R.id.hr_tile, R.id.hr, R.id.hr_label)

        // Bottom: the power chart in the space of the next box (48 dp + 6 dp) and the profile.
        v.setViewVisibility(R.id.next_box, View.GONE)
        v.setViewVisibility(R.id.countdown_box, View.GONE)
        v.setViewVisibility(R.id.chart, View.GONE)
        val chartW = (config.viewSize.first - 16 * density).toInt()
        val chartH = ((48 + 6) * density + chartHeightPx).toInt().coerceAtLeast(1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            v.setViewLayoutHeight(R.id.free_chart, chartH.toFloat(), TypedValue.COMPLEX_UNIT_PX)
        }
        if (chartW > 0) {
            v.setImageViewBitmap(R.id.free_chart, powerChart.render(chartW, chartH, s.powerZones, s.profileFtp, s.freeChartSpan, density * scale))
            v.setViewVisibility(R.id.free_chart, View.VISIBLE)
        }
        v.setOnClickPendingIntent(R.id.free_chart, freeChartIntent)
        return v
    }

    /** A clock for a TextView: an hour or more as "1:07" with a small ":48" (see [splitLongClock]). */
    private fun clockText(text: String): CharSequence {
        val (big, small) = splitLongClock(text) ?: return text
        return SpannableString(big + small).apply {
            setSpan(RelativeSizeSpan(CLOCK_SECONDS_SCALE), big.length, big.length + small.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /** Free ride: the big number for [focus] (watts, rpm, speed or bpm). */
    private fun freeBigText(s: ScreenState, focus: FreeFocus): String = when (focus) {
        FreeFocus.POWER -> s.power3s?.toString()
        FreeFocus.CADENCE -> s.cadence?.takeIf { it > 0 }?.toString()
        FreeFocus.SPEED -> s.speedMs?.let { String.format(java.util.Locale.forLanguageTag("pl"), "%.1f", it * if (s.imperial) 2.236936 else 3.6) }
        FreeFocus.HEART_RATE -> s.heartRate?.takeIf { it > 0 }?.toString()
    } ?: "--"

    /** "Z3 Tempo" for a 0-based power zone. */
    private fun zoneName(zone: Int): String = context.getString(
        when (zone) {
            0 -> R.string.zone_1
            1 -> R.string.zone_2
            2 -> R.string.zone_3
            3 -> R.string.zone_4
            4 -> R.string.zone_5
            else -> R.string.zone_6
        },
    )

    /**
     * Free ride, number layouts: the badge right of the top row. With the watts big, the power zone
     * they're in, filled with its colour (hidden without power); otherwise what the big number is.
     */
    private fun applyZoneBadge(v: RemoteViews, s: ScreenState, focus: FreeFocus, zone: Int?) {
        val text = when (focus) {
            FreeFocus.POWER -> zone?.let { zoneName(it) }
            FreeFocus.CADENCE -> context.getString(R.string.focus_cadence)
            FreeFocus.SPEED -> context.getString(if (s.imperial) R.string.focus_speed_mph else R.string.focus_speed_kmh)
            FreeFocus.HEART_RATE -> context.getString(R.string.focus_hr)
        }
        if (text == null) {
            v.setViewVisibility(R.id.zone_badge, View.GONE)
            return
        }
        v.setViewVisibility(R.id.zone_badge, View.VISIBLE)
        v.setTextViewText(R.id.zone_badge, text)
        if (focus == FreeFocus.POWER && zone != null) {
            val palette = ZonePalette.current
            setBg(v, R.id.zone_badge, palette.tiles[zone.coerceAtMost(palette.tiles.size - 1)])
            v.setTextColor(R.id.zone_badge, inkOn(s, palette.fills[zone.coerceAtMost(palette.fills.size - 1)]))
        } else {
            setBg(v, R.id.zone_badge, R.drawable.bg_outline)
            v.setTextColor(R.id.zone_badge, color(R.color.text))
        }
    }

    /**
     * Free ride (no workout loaded): big 3 s watts, lap average and heart rate tiles (the heart
     * rate tile takes the colour of the current HR zone), then Karoo's lap number, lap time and
     * last lap. The gear opens the Workouts page to load a workout.
     */
    private fun renderFree(s: ScreenState): RemoteViews {
        // Karoo native styling: watts first, a LAP TIME row, Lap avg and HR as full-size Karoo data
        // fields and Last lap at the bottom (field_free_karoo.xml).
        val karoo = s.karooStyle
        val layout = if (karoo) R.layout.field_free_karoo else R.layout.field_free
        val v = RemoteViews(context.packageName, layout)
        applyAppearance(v, layout)
        (
            if (karoo) {
                listOf(
                    R.id.free_lap_avg to 48f, R.id.free_hr to 48f, R.id.free_lap_label to 15f, R.id.free_hr_label to 15f,
                    R.id.free_cad to 48f, R.id.free_cad_label to 15f,
                    R.id.free_lap_time to 23f,
                )
            } else {
                listOf(
                    R.id.free_lap_avg to 36f, R.id.free_hr to 36f,
                    R.id.free_lap_label to 13f, R.id.free_hr_label to 13f,
                    R.id.free_cad to 36f, R.id.free_cad_label to 13f,
                    R.id.free_lap_number to 15f, R.id.free_lap_time to 40f, R.id.free_last_lap to 14f,
                )
            }
        ).forEach { (id, sp) -> v.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_PX, sp * density * scale) }

        v.setTextViewText(R.id.free_watts, s.power3s?.toString() ?: "--")

        // The ride's power at the bottom, coloured by the Karoo's 6 power zones; tap for the span.
        val chartW = (config.viewSize.first - 16 * density).toInt()
        // Taller than the workout profile: without a workout the big watts number can spare it.
        val chartH = (FREE_CHART_DP * density * scale).toInt().coerceAtLeast(1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            v.setViewLayoutHeight(R.id.free_chart, chartH.toFloat(), TypedValue.COMPLEX_UNIT_PX)
        }
        val history = if (chartW > 0) {
            powerChart.render(chartW, chartH, s.powerZones, s.profileFtp, s.freeChartSpan, density * scale)
        } else {
            null
        }
        v.setOnClickPendingIntent(R.id.free_chart, freeChartIntent)
        if (history != null) {
            v.setViewVisibility(R.id.free_chart, View.VISIBLE)
            v.setImageViewBitmap(R.id.free_chart, history)
        } else {
            v.setViewVisibility(R.id.free_chart, View.GONE)
        }
        v.setTextViewText(R.id.free_lap_label, context.getString(if (s.lapShowsNp) R.string.np else R.string.lap_avg))
        v.setTextViewText(R.id.free_lap_avg, (if (s.lapShowsNp) s.freeLapNp else s.lapPowerAvg)?.toString() ?: "--")
        v.setOnClickPendingIntent(R.id.free_lap_tile, lapNpToggleIntent)
        // HR tile: tap to switch between the current heart rate and the lap's average ("LAP HR").
        v.setTextViewText(R.id.free_hr, s.shownHr?.toString() ?: "--")
        v.setTextViewText(
            R.id.free_hr_label,
            context.getString(if (s.hrShowsLap) R.string.lap_hr else if (karoo) R.string.hr else R.string.heart_rate),
        )
        v.setOnClickPendingIntent(R.id.free_hr_tile, lapHrToggleIntent)

        // Cadence: a third tile once a cadence sensor (or power meter) reports it.
        val cadence = s.cadence?.takeIf { it > 0 }
        v.setViewVisibility(R.id.free_cad_tile, if (cadence != null || freeCadSeen) View.VISIBLE else View.GONE)
        if (cadence != null) freeCadSeen = true
        v.setTextViewText(R.id.free_cad_label, context.getString(R.string.cadence))
        v.setTextViewText(R.id.free_cad, cadence?.toString() ?: "--")

        // The tile's tint follows the heart rate it shows.
        val zoneBg = when (s.zoneOf(s.shownHr)) {
            1 -> R.drawable.bg_hr_z1
            2 -> R.drawable.bg_hr_z2
            3 -> R.drawable.bg_hr_z3
            4 -> R.drawable.bg_hr_z4
            5 -> R.drawable.bg_hr_z5
            else -> null
        }
        // Soft tint of the HR zone colour; text keeps the normal colours and the heart stays red.
        setBg(v, R.id.free_hr_tile, zoneBg ?: if (karoo) R.drawable.bg_tile_tonal else R.drawable.bg_tile)

        v.setTextViewText(R.id.free_lap_number, s.lapNumber?.let { context.getString(R.string.lap_number, it) } ?: "")
        v.setTextViewText(R.id.free_lap_time, s.lapTimeSec?.let(::formatClock) ?: "--:--")
        // Last lap: time, average watts and average heart rate ("8:20 · 271 W · 142 bpm"). Karoo
        // style has its own "LAST LAP" label above, so only the values.
        val last = s.lastLapTimeSec?.takeIf { it > 0 }?.let { time ->
            val parts = listOfNotNull(
                formatClock(time),
                s.lastLapPowerAvg?.let { "$it W" },
                s.lastLapHrAvg?.takeIf { it > 0 }?.let { context.getString(R.string.bpm_value, it) },
            ).joinToString(" · ")
            if (karoo) parts else context.getString(R.string.last_lap_no_power, parts)
        }
        v.setTextViewText(R.id.free_last_lap, last ?: "")
        v.setOnClickPendingIntent(R.id.free_btn_settings, settingsIntent)
        return v
    }

    /**
     * "Interval 3 / 20", or "3 / 20 · Spokojny start" when the step has a coach's note (scrolled
     * when it's too long). Cadence has its own tile.
     */
    private fun intervalLabel(s: ScreenState): CharSequence {
        val step = s.currentStep
        if (step?.note == null) return context.getString(R.string.interval_of, s.stepIndex + 1, s.stepCount)
        val prefix = "${s.stepIndex + 1} / ${s.stepCount}"
        // Room for the label: the row minus the time left on its right (and Karoo style's timer icon).
        val timePx = measure("\u2212" + "00:00", if (s.karooStyle) 23f else 30f, bold = true, karoo = false)
        val avail = config.viewSize.first - (16 + 8 + if (s.karooStyle) 16 else 0) * density - timePx
        return ticker(intervalTicker, prefix, step.note, avail, if (s.karooStyle) 13f else INTERVAL_LABEL_SP, s.karooStyle)
    }

    /** "Next up · 92–98 rpm · Dwuminutówka 2" when the step has a cadence target or note. */
    private fun withDetails(label: String, step: PlanStep, karoo: Boolean): String {
        val prefix = (listOf(label) + listOfNotNull(step.cadenceText)).joinToString(SEP)
        // Between the 56 dp ⏮ and ⏭ buttons.
        val avail = config.viewSize.first - (16 + 112 + 16) * density
        return ticker(nextTicker, prefix, step.note, avail, NEXT_LABEL_SP, karoo)
    }

    /** When the note being scrolled first showed, per label. */
    private class Ticker(var text: String? = null, var since: Long = 0L)
    private val intervalTicker = Ticker()
    private val nextTicker = Ticker()

    /**
     * "[prefix] · [note]". A note too long for [availPx] scrolls word by word, one step per redraw
     * (the field redraws about once a second): it waits at the start, moves along until its end
     * shows, waits there, then starts again. When the prefix leaves too little room for a
     * readable piece of the note, the line takes turns: the prefix alone, then the note across
     * the whole width.
     */
    private fun ticker(t: Ticker, prefix: String, note: String?, availPx: Float, sp: Float, karoo: Boolean): String {
        if (note.isNullOrBlank()) return prefix
        val full = prefix + SEP + note
        val bold = !karoo
        if (measure(full, sp, bold, karoo) <= availPx) return full
        val now = SystemClock.elapsedRealtime()
        // Keyed on the note only: the prefix's live cadence changes every second.
        if (t.text != note) {
            t.text = note
            t.since = now
        }
        val beside = availPx - measure(prefix + SEP, sp, bold, karoo)
        val frames: List<String> = if (beside >= availPx * BESIDE_MIN) {
            noteWindows(note, beside, sp, karoo).let { w ->
                List(HOLD) { w.first() } + w + List(HOLD) { w.last() }
            }.map { prefix + SEP + it }
        } else {
            List(PREFIX_HOLD) { prefix } +
                noteWindows(note, availPx, sp, karoo).let { w -> List(HOLD - 1) { w.first() } + w + List(HOLD) { w.last() } }
        }
        val frame = ((now - t.since) / 1000L % frames.size).toInt()
        return frames[frame]
    }

    /**
     * The note cut into pieces that fit [roomPx], each starting one word later than the one
     * before ("…" marks text cut on either side), until the end of the note shows.
     */
    private fun noteWindows(note: String, roomPx: Float, sp: Float, karoo: Boolean): List<String> {
        val words = note.split(' ').filter { it.isNotEmpty() }
        val fits = { text: String -> measure(text, sp, !karoo, karoo) <= roomPx }
        val out = mutableListOf<String>()
        for (from in words.indices) {
            var to = from + 1 // at least one word (the TextView ellipsizes a word too long alone)
            while (to < words.size) {
                val candidate = (if (from > 0) "\u2026" else "") + words.subList(from, to + 1).joinToString(" ") +
                    (if (to + 1 < words.size) "\u2026" else "")
                if (!fits(candidate)) break
                to++
            }
            out += (if (from > 0) "\u2026" else "") + words.subList(from, to).joinToString(" ") +
                (if (to < words.size) "\u2026" else "")
            if (to >= words.size) break
        }
        return out.ifEmpty { listOf(note) }
    }

    private val measurePaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG)

    /** Width in px of [text] at [sp], roughly as the field draws it. */
    private fun measure(text: String, sp: Float, bold: Boolean, karoo: Boolean): Float {
        measurePaint.textSize = sp * density * scale
        measurePaint.typeface = when {
            karoo -> Typeface.create("sans-serif-condensed", Typeface.NORMAL)
            bold -> Typeface.DEFAULT_BOLD
            else -> Typeface.DEFAULT
        }
        return measurePaint.measureText(if (karoo) text.uppercase() else text)
    }

    private fun summary(step: PlanStep): String = if (!step.hasTarget) {
        formatDuration(step.durationSec)
    } else if (step.isRange && step.rangeLow != null && step.rangeHigh != null) {
        context.getString(R.string.step_summary_ramp, formatDuration(step.durationSec), w(step.rangeLow), w(step.rangeHigh))
    } else if (step.isRamp) {
        context.getString(R.string.step_summary_ramp, formatDuration(step.durationSec), w(step.startWatts), w(step.endWatts))
    } else {
        context.getString(R.string.step_summary, formatDuration(step.durationSec), w(step.startWatts))
    }

    private fun summaryWithZone(step: PlanStep, ftp: Int?): String {
        val zone = Zones.zoneOf(step.avgWatts, ftp) ?: return summary(step)
        return "${summary(step)} · Z$zone"
    }

    /** Karoo-style cell values: IBM Plex Sans Medium (sans-serif on the Karoo), 90% wide, tighter. */
    private val numberPaint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        textScaleX = 0.9f
        letterSpacing = -0.05f
    }

    /**
     * The gauge's space on screen (the ImageView's height). The Karoo doesn't tell the app when a
     * route makes the field shorter, so it's worked out from the layout (measured on a Karoo 3)
     * and the navigation state; the bitmap is drawn at that size so the arc can use all of it.
     */
    private fun gaugeHeightPx(karoo: Boolean, navigating: Boolean): Int {
        val dp = (if (karoo) GAUGE_KAROO_DP else GAUGE_REGULAR_DP) - (if (navigating) ROUTE_DP else 0f)
        return (dp * density * scale).toInt().coerceAtLeast(1)
    }

    /** Largest size up to [CELL_VALUE_SP] at which [text] fits in a Karoo-style cell. */
    private fun cellValueSp(text: String): Float {
        val tiles = ((if (cadTileShown) 3f else 2f) - (if (lapHiddenForJump || leftTileGone) 1f else 0f) - (if (rightTileGone) 1f else 0f)).coerceAtLeast(1f)
        val cellPx = ((config.viewSize.first - 16 * density) / tiles - 3 * density - 12 * density).coerceAtLeast(1f)
        var sp = CELL_VALUE_SP
        while (sp > 16f) {
            numberPaint.textSize = sp * density * scale
            if (numberPaint.measureText(text) <= cellPx) break
            sp -= 1f
        }
        return sp
    }

    private val classicPaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }

    private var karooNow = false

    /**
     * A tile's label. Classic layouts write a short label out in two turns instead of
     * abbreviating it ("Śr. okr." → "Średnia", then "okrążenia"), each at the tile-label size or a
     * little smaller to fit. Karoo native styling keeps its own short labels.
     */
    private fun setTileLabel(v: RemoteViews, id: Int, label: String) {
        if (karooNow) {
            v.setTextViewText(id, label)
            return
        }
        val text = labelTurns()[label]?.get(labelFrame()) ?: label
        v.setTextViewText(id, text)
        val sp = fitSp(text, TILE_LABEL_SP, TILE_LABEL_MIN_SP, classicCellPx()) ?: TILE_LABEL_MIN_SP
        v.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_PX, sp * density * scale)
    }

    private var turns: Map<String, List<String>>? = null

    private fun labelTurns(): Map<String, List<String>> = turns ?: run {
        fun g(id: Int) = context.getString(id)
        val lap = g(R.string.turn_lap)
        val ride = g(R.string.turn_ride)
        mapOf(
            g(R.string.lap_avg) to listOf(g(R.string.turn_avg), lap),
            g(R.string.np) to listOf("NP", lap),
            g(R.string.lap_hr) to listOf(g(R.string.heart_rate), lap),
            g(R.string.ride_avg) to listOf(g(R.string.turn_avg), ride),
            g(R.string.ride_np) to listOf("NP", ride),
            g(R.string.ride_hr) to listOf(g(R.string.heart_rate), ride),
            g(R.string.ride_if) to listOf("IF", ride),
            g(R.string.ride_tss) to listOf("TSS", ride),
            g(R.string.lap_cadence) to listOf(g(R.string.cadence), lap),
            g(R.string.ride_cadence) to listOf(g(R.string.cadence), ride),
            g(R.string.target_range) to listOf(g(R.string.turn_range), g(R.string.turn_target)),
            g(R.string.target) to listOf(g(R.string.target), g(R.string.target_power_word)),
        ).also { turns = it }
    }

    /** Which of two labels taking turns shows now: each stays [LABEL_TURN_MS]. */
    private fun labelFrame(): Int = ((SystemClock.elapsedRealtime() / LABEL_TURN_MS) % 2).toInt()

    /** Room for text inside a classic tile (8dp padding each side). */
    private fun classicCellPx(): Float {
        val tiles = ((if (cadTileShown) 3f else 2f) - (if (lapHiddenForJump || leftTileGone) 1f else 0f) - (if (rightTileGone) 1f else 0f)).coerceAtLeast(1f)
        return ((config.viewSize.first - 16 * density) / tiles - 6 * density - 16 * density - 2 * density).coerceAtLeast(1f)
    }

    /** Largest bold size from [maxSp] down to [minSp] at which [text] fits [roomPx], or null. */
    private fun fitSp(text: String, maxSp: Float, minSp: Float, roomPx: Float): Float? {
        var sp = maxSp
        while (sp >= minSp) {
            if (measure(text, sp, bold = true, karoo = false) <= roomPx) return sp
            sp -= 1f
        }
        return null
    }

    /** Largest size up to 22sp at which [text] fits in a classic tile (8dp padding each side). */
    private fun classicCellSp(text: String): Float {
        val cellPx = classicCellPx()
        var sp = CLASSIC_CELL_SP
        while (sp > 12f) {
            classicPaint.textSize = sp * density * scale
            if (classicPaint.measureText(text) <= cellPx) break
            sp -= 1f
        }
        return sp
    }

    private var lapText = ""
    private var targetText = ""
    private var hrText = ""
    private var freeHrShown: Int? = null

    /** Text on the filled cadence and lap tiles (Settings › Napisy na kolorowych kafelkach). */
    /** Heart rate drift: blue under 0 %, green from 0 to 5 %, red above 5 %. */
    private fun driftColor(pct: Double): Int = when {
        pct < 0.0 -> R.color.cad_bg_under
        pct <= 5.0 -> R.color.cad_bg_in
        else -> R.color.cad_bg_over
    }

    private fun applyDriftTile(v: RemoteViews, s: ScreenState, pct: Double?, tile: Int, value: Int, label: Int) {
        if (pct == null) return
        setBg(v, tile, when {
            pct < 0.0 -> R.drawable.bg_cad_under
            pct <= 5.0 -> R.drawable.bg_cad_in
            else -> R.drawable.bg_cad_over
        })
        v.setTextColor(value, filledInk(s))
        v.setTextColor(label, filledInk(s))
    }

    /** Text on a [fill] colour resource: Settings › Tekst na wypełnionych kafelkach (auto: the better contrast). */
    private fun inkOn(s: ScreenState, fill: Int): Int = when (s.filledText) {
        FilledText.WHITE -> 0xFFFFFFFF.toInt()
        FilledText.BLACK -> 0xFF000000.toInt()
        FilledText.AUTO -> if (android.graphics.Color.luminance(color(fill)) > 0.18f) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }

    private fun filledInk(s: ScreenState): Int =
        if (s.filledText == FilledText.BLACK) 0xFF000000.toInt() else color(R.color.cad_on)

    /**
     * Settings › Koniec interwału: in the interval's last 5 s the clock flashes, a second amber
     * text, a second an amber block with dark text, so the end shows without the beeps.
     */
    private fun applyClockFlash(v: RemoteViews, s: ScreenState) {
        if (!s.intervalEndAlert.flashes) return
        if (s.waiting || s.finished || s.paused || s.workoutPaused || s.countdown != null) return
        val left = s.intervalRemainingSec ?: return
        if (left !in 1..IntervalEndAlert.FLASH_SECONDS) return
        // A little room around the digits for the amber block (the same in both phases, so the
        // clock doesn't shift each second).
        val padX = (5 * density).toInt()
        v.setViewPadding(R.id.time_left, padX, 0, padX, 0)
        if (left % 2 == 1) {
            v.setInt(R.id.time_left, "setBackgroundResource", R.drawable.bg_clock_flash)
            v.setTextColor(R.id.time_left, 0xFF000000.toInt())
        } else {
            v.setTextColor(R.id.time_left, color(R.color.clock_flash))
        }
    }

    /**
     * Settings › Tło kafelka tętna: the HR tile filled with the zone colour of [hr] (Karoo or
     * Garmin / Zwift palette), black or white text, whichever reads better on it.
     */
    private fun applyHrZoneTile(v: RemoteViews, s: ScreenState, hr: Int?, tile: Int = R.id.hr_tile, value: Int = R.id.hr, label: Int = R.id.hr_label) {
        if (!s.hrTileZone || s.paused) return
        val zone = s.zoneOf(hr?.takeIf { it > 0 }) ?: return
        val palette = s.zonePalette
        val i = palette.hrIndex(zone)
        setBg(v, tile, palette.tiles[i])
        val ink = when (s.filledText) {
            FilledText.WHITE -> 0xFFFFFFFF.toInt()
            FilledText.BLACK -> 0xFF000000.toInt()
            // Whichever of black and white contrasts more (WCAG).
            FilledText.AUTO -> if (android.graphics.Color.luminance(color(palette.fills[i])) > 0.18f) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        v.setTextColor(value, ink)
        v.setTextColor(label, ink)
    }
    private var cadText = ""
    private var cadTileShown = false
    /** Cadence reported at least once: the free-ride tile stays (shows -- when it drops to 0). */
    private var freeCadSeen = false
    private var lapHiddenForJump = false
    /** A tile switched off in Settings › Lewy / Prawy kafelek. */
    private var leftTileGone = false
    private var rightTileGone = false
    /** Today's intensity: step summaries ("3m @ 180–207W") show the scaled watts too. */
    private var intensityPct = 100

    private fun w(watts: Int?): Int? = watts?.let { if (intensityPct == 100) it else Math.round(it * intensityPct / 100f) }

    private fun applyTextSizes(v: RemoteViews, gaugeMode: Boolean, karoo: Boolean) {
        // Must match the sp sizes in the layouts (the reference size).
        val sizes = mutableListOf(
            R.id.paused_text to 13f, R.id.next_label to NEXT_LABEL_SP, R.id.confirm_text to 17f,
            R.id.move_cancelled_text to 16f, R.id.countdown to 31f,
        )
        if (karoo) {
            // Karoo native styling: one compact block under the watts, the same on every screen:
            // 13sp labels, 28sp values (smaller only if a value doesn't fit), 23sp time.
            sizes += listOf(R.id.lap_avg to cellValueSp(lapText), R.id.lap_avg_label to 13f, R.id.interval_label to 13f, R.id.time_left to 23f)
            sizes += listOf(R.id.cad_value to cellValueSp(cadText), R.id.cad_label to 13f)
            sizes += if (gaugeMode) {
                // top row: target range in the top-row HR's type; HR is a cell
                listOf(R.id.hr to cellValueSp(hrText), R.id.hr_label to 13f, R.id.target to 20f, R.id.target_next to 14f)
            } else {
                // top row: heart rate (Plex Sans SemiBold); Target is a cell
                listOf(R.id.hr to 20f, R.id.target to cellValueSp(targetText), R.id.target_label to 13f)
            }
        } else {
            // Tile values at 22sp, smaller when one doesn't fit its tile (a range like "193–215"
            // next to the cadence tile).
            sizes += listOf(R.id.interval_label to INTERVAL_LABEL_SP, R.id.time_left to 30f, R.id.lap_avg to classicCellSp(lapText))
            sizes += listOf(R.id.cad_value to classicCellSp(cadText), R.id.cad_label to 14f)
            sizes += if (gaugeMode) {
                listOf(R.id.hr to classicCellSp(hrText), R.id.hr_label to 14f, R.id.lap_avg_label to 14f, R.id.target_label to 11f, R.id.target to 18f, R.id.target_next to 14f)
            } else {
                listOf(R.id.hr to 18f, R.id.target to classicCellSp(targetText), R.id.target_next to 16f)
            }
        }
        sizes.forEach { (id, sp) -> v.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_PX, sp * density * scale) }
        if (karoo) {
            // A shrunk cell value has less room under its baseline, so it would sit lower than a
            // full-size one: pad it up by the difference, so every value sits on the same line.
            listOf(R.id.lap_avg to lapText, R.id.target to targetText, R.id.hr to hrText, R.id.cad_value to cadText).forEach { (id, text) ->
                if (id == R.id.hr && !gaugeMode) return@forEach      // the top-row HR, not a cell
                if (id == R.id.target && gaugeMode) return@forEach   // the top-row target, not a cell
                v.setViewPadding(id, 0, 0, 0, baselineLift(cellValueSp(text)))
            }
        }
    }

    /** How much higher a cell value at [sp] has to sit to share the full-size value's baseline. */
    private fun baselineLift(sp: Float): Int {
        numberPaint.textSize = CELL_VALUE_SP * density * scale
        val full = numberPaint.fontMetrics.descent
        numberPaint.textSize = sp * density * scale
        return (full - numberPaint.fontMetrics.descent).toInt().coerceAtLeast(0)
    }

    private fun color(id: Int) = ContextCompat.getColor(res, id)

    private fun actionIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, ActionReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        /** The label over the next interval ("Start od 1 / 13", "Następny · …"). */
        private const val NEXT_LABEL_SP = 14f
        /** The interval's label beside its clock ("1 / 13 · Progresja"), classic layouts. */
        private const val INTERVAL_LABEL_SP = 16f
        /** Classic tile labels, and the smallest they shrink to before shortening. */
        private const val TILE_LABEL_SP = 14f
        private const val TILE_LABEL_MIN_SP = 12f
        /** How long each of two alternating tile labels stays ("Kadencja" / "85–90"). */
        private const val LABEL_TURN_MS = 3000L
        /** Free ride: the last lap's values above the arc take turns, each this long. */
        private const val LAST_LAP_TURN_MS = 2000L
        /** Free ride: the last lap's value above the arc (the target there is 18sp). */
        private const val LAST_LAP_VALUE_SP = 15f
        private const val SEP = " \u00b7 "
        /** Redraws (about seconds) a scrolled note waits at its start and at its end. */
        private const val HOLD = 2
        /** The prefix alone shows this many redraws when the line takes turns. */
        private const val PREFIX_HOLD = 3
        /** Below this share of the line, the note doesn't go beside the prefix. */
        private const val BESIDE_MIN = 0.45f
        /** Gear and pause icons: 55% of the text colour. */
        private const val ICON_ALPHA = 140
        private const val REF_W_DP = 255f
        private const val REF_H_DP = 385f
        private const val CHART_DP = 56f
        /** Free-ride power chart height (the workout profile is [CHART_DP]). */
        private const val FREE_CHART_DP = 96f
        private const val CELL_VALUE_SP = 28f
        private const val CLASSIC_CELL_SP = 22f
        /** Height of the gauge's space on a full page without a route (measured), and how much a route takes. */
        private const val GAUGE_KAROO_DP = 128.7f   // 241 px on a Karoo 3 (162 px with a route)
        private const val GAUGE_REGULAR_DP = 119.2f  // 224 px on a Karoo 3 (145 px with a route)
        private const val ROUTE_DP = 42.1f          // a route makes the field 79 px shorter


    }
}
