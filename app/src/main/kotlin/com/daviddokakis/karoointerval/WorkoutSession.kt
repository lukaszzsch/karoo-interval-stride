package com.daviddokakis.karoointerval

import android.os.SystemClock
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.MarkLap
import io.hammerhead.karooext.models.OnNavigationState
import io.hammerhead.karooext.models.PerformHardwareAction
import io.hammerhead.karooext.models.PlayBeepPattern
import io.hammerhead.karooext.models.RideState
import io.hammerhead.karooext.models.UserProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.math.roundToInt

/**
 * Runs the loaded workout: keeps time while the ride is recording, moves between steps,
 * handles the 5 s countdown when jumping back or forward, and collects power/HR for the screen.
 *
 * Karoo's own workout player isn't used, so steps can be changed in both directions.
 * All work runs on a single-threaded dispatcher, so the mutable fields need no locking.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkoutSession(
    private val karoo: KarooSystemService,
    private val store: PlanStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    private val _state = MutableStateFlow(ScreenState())
    val state: StateFlow<ScreenState> = _state

    private var recording = false
    private var elapsedInStepMs = 0L
    private var lastTick = 0L
    private var lapSum = 0.0
    private var lapSamples = 0
    private val lapNp = LapNp()
    private val freeLapNp = LapNp()
    private var countdownJob: Job? = null
    private var finishArmJob: Job? = null

    /** The workout is over (last interval done, or ended early with ⏭): one lap, a beep. */
    private fun finishWorkout() {
        val step = _state.value.currentStep ?: return
        _state.update { it.copy(finished = true, finishArmed = false, elapsedInStepSec = step.durationSec, summary = summaryNow()) }
        karoo.dispatch(MarkLap)
        beep(GO_TONE)
        store.clearProgress()
    }
    /** Jump being chosen (3 s confirmation), see [jumpStops]. */
    private var selectionPos: Int? = null
    private var selectJob: Job? = null
    private var autoConfirmJob: Job? = null
    private var moveCancelledJob: Job? = null
    private var started = false
    /** A changed version of the running workout from a sync mid-ride: loads when the ride ends. */
    private var heldPlan: WorkoutPlan? = null
    /**
     * The Karoo ride started together with the workout's start countdown (▶ or the Karoo's start
     * button on a trainer profile): no lap of its own for the countdown's 5 s then.
     */
    private var rideStartsWithWorkout = false

    /** Interval screens currently showing. While one is, it plays the countdown beeps (see [onCountdownShown]). */
    private val viewsActive = java.util.concurrent.atomic.AtomicInteger(0)

    fun viewStarted() { viewsActive.incrementAndGet() }
    fun viewStopped() { viewsActive.decrementAndGet() }

    /**
     * Called by the interval screen right after a new countdown number is on screen, so the beep
     * matches what the rider sees (Karoo only redraws the field about once a second).
     */
    fun onCountdownShown() {
        scope.launch { beep(TICK_TONE) }
    }

    /** Tapping the watts cycles plain → coloured number → coloured background → both. */
    fun toggleWattsColor() {
        scope.launch {
            val mode = _state.value.wattsMode.next()
            store.wattsMode = mode
            _state.update { it.copy(wattsMode = mode) }
            Timber.i("Watts mode -> $mode")
        }
    }

    /** Tapping the chart toggles between the whole workout and a zoom on the current interval. */
    fun toggleChartZoom() {
        scope.launch { _state.update { it.copy(chartZoomed = !it.chartZoomed) } }
    }

    fun start() {
        if (started) return
        started = true

        scope.launch {
            // Raw power feeds the lap average…
            karoo.streamDataFlow(DataType.Type.POWER).collect { onPower(it.single()) }
        }
        scope.launch {
            // …and the big number shows Karoo's power, smoothed as chosen in Settings (instant,
            // 3 s, 5 s or 10 s); switching takes effect right away.
            store.powerSmoothing.collectLatest { smoothing ->
                karoo.streamDataFlow(smoothing.power).collect { s ->
                    _state.update { it.copy(power3s = s.single()?.roundToInt()) }
                }
            }
        }
        scope.launch {
            karoo.streamDataFlow(DataType.Type.HEART_RATE).collect { s ->
                // The finished workout's average heart rate counts while it runs.
                s.single()?.let { hr -> if (workoutRunning()) { hrSum += hr; hrSamples++ } }
            }
        }
        collectInt(DataType.Type.AVERAGE_POWER) { v -> _state.update { it.copy(rideAvgPower = v) } }
        collectInt(DataType.Type.AVERAGE_HR) { v -> _state.update { it.copy(rideAvgHr = v) } }
        collectInt(DataType.Type.NORMALIZED_POWER) { v -> _state.update { it.copy(rideNp = v) } }
        collectInt(DataType.Type.TRAINING_STRESS_SCORE) { v -> _state.update { it.copy(rideTss = v) } }
        collectInt(DataType.Type.MAX_POWER) { v -> _state.update { it.copy(rideMaxPower = v) } }
        scope.launch {
            karoo.streamDataFlow(DataType.Type.INTENSITY_FACTOR).collect { s ->
                _state.update { it.copy(rideIf = s.single()?.takeIf { v -> v > 0 }) }
            }
        }
        scope.launch { store.topRow.collect { t -> _state.update { it.copy(topRow = t) } } }
        scope.launch {
            karoo.streamDataFlow(DataType.Type.HEART_RATE).collect { s ->
                _state.update { it.copy(heartRate = s.single()?.roundToInt()) }
            }
        }
        scope.launch {
            // null until the first state: an app started mid-ride doesn't take that for a fresh start.
            var wasIdle: Boolean? = null
            karoo.consumerFlow<RideState>().collect { ride ->
                recording = ride is RideState.Recording
                _state.update { it.copy(paused = ride is RideState.Paused, rideIdle = ride is RideState.Idle) }
                // On a trainer profile the Karoo's start button starts the workout too: a ride that
                // starts with a workout waiting for START begins it (the usual 5 s countdown). Not
                // when ▶ already did (its countdown runs), nor for a workout picked mid-ride.
                val st = _state.value
                if (wasIdle == true && recording && st.indoor && st.plan != null && st.waiting && countdownJob?.isActive != true) {
                    Timber.i("Ride started on a trainer profile: the workout starts with it")
                    rideStartsWithWorkout = true
                    startCountdown(st.stepIndex)
                }
                wasIdle = ride is RideState.Idle
                // No ride (not started, finished or discarded): start the workout from the top
                // next time. Progress is only kept while a ride is recording or paused.
                if (ride is RideState.Idle) {
                    resetToStart()
                    PowerHistory.clear()
                    rideDrift.reset()
                    lapDrift.reset()
                    _state.update { it.copy(rideDriftPct = null, lapDriftPct = null, lapCaloriesStart = null) }
                    // A changed version of the workout that came in mid-ride loads now.
                    heldPlan?.let { newer ->
                        heldPlan = null
                        Timber.i("Ride over: loading the changed version of ${newer.name}")
                        loadPlan(newer)
                    }
                }
            }
        }
        // Navigating (a route or a destination): the Karoo shows its route pill and makes the field
        // shorter without telling the app, so the gauge is sized for the shorter field.
        scope.launch {
            karoo.consumerFlow<OnNavigationState>().collect { nav ->
                _state.update { it.copy(navigating = nav.state !is OnNavigationState.NavigationState.Idle) }
            }
        }
        scope.launch {
            karoo.consumerFlow<UserProfile>().collect { profile ->
                _state.update {
                    it.copy(
                        profileFtp = profile.ftp.takeIf { ftp -> ftp > 0 },
                        hrZones = profile.heartRateZones.map { z -> z.min..z.max },
                        powerZones = profile.powerZones.map { z -> z.min..z.max },
                        imperial = profile.preferredUnit.distance == UserProfile.PreferredUnit.UnitType.IMPERIAL,
                    )
                }
            }
        }
        // Karoo's lap data for the free-ride screen (times come in milliseconds).
        collectInt(DataType.Type.LAP_NUMBER) { v ->
            if (v != _state.value.lapNumber) {
                // A new lap: its NP, drift and calories start over.
                freeLapNp.reset()
                lapDrift.reset()
                _state.update { it.copy(lapCaloriesStart = it.calories, lapDriftPct = null) }
            }
            _state.update { it.copy(lapNumber = v, freeLapNp = freeLapNp.value) }
        }
        collectInt(DataType.Type.ELAPSED_TIME_LAP, divideBy = 1000) { v -> _state.update { it.copy(lapTimeSec = v) } }
        collectInt(DataType.Type.ELAPSED_TIME, divideBy = 1000) { v -> _state.update { it.copy(rideTimeSec = v) } }
        collectInt(DataType.Type.POWER_LAP) { v -> _state.update { it.copy(lapPowerAvg = v) } }
        collectInt(DataType.Type.ELAPSED_TIME_LAST_LAP, divideBy = 1000) { v -> _state.update { it.copy(lastLapTimeSec = v) } }
        collectInt(DataType.Type.AVERAGE_POWER_LAST_LAP) { v -> _state.update { it.copy(lastLapPowerAvg = v) } }
        collectInt(DataType.Type.AVERAGE_LAP_HR) { v -> _state.update { it.copy(lapHrAvg = v) } }
        collectInt(DataType.Type.AVERAGE_HR_LAST_LAP) { v -> _state.update { it.copy(lastLapHrAvg = v) } }
        collectInt(DataType.Type.AVERAGE_CADENCE_LAST_LAP) { v -> _state.update { it.copy(lastLapCadence = v) } }
        // Cadence, smoothed as chosen in Settings (instant by default, like Karoo's Cadence field).
        scope.launch {
            store.cadenceSmoothing.collectLatest { smoothing ->
                karoo.streamDataFlow(smoothing.cadence).collect { s ->
                    _state.update { it.copy(cadence = s.single()?.roundToInt()) }
                }
            }
        }
        scope.launch { store.tileOutline.collect { on -> _state.update { it.copy(tileOutline = on) } } }
        scope.launch { store.zonePalette.collect { p -> _state.update { it.copy(zonePalette = p) } } }
        scope.launch { store.gaugeRedOutside.collect { on -> _state.update { it.copy(gaugeRedOutside = on) } } }
        scope.launch { store.nearRangeWatts.collect { w -> _state.update { it.copy(nearRangeWatts = w) } } }
        scope.launch { store.hrTileZone.collect { on -> _state.update { it.copy(hrTileZone = on) } } }
        scope.launch { store.intervalEndAlert.collect { a -> _state.update { it.copy(intervalEndAlert = a) } } }
        scope.launch { store.filledText.collect { t -> _state.update { it.copy(filledText = t) } } }
        collectInt(DataType.Type.CADENCE_LAP) { v -> _state.update { it.copy(lapCadence = v?.takeIf { c -> c > 0 }) } }
        collectInt(DataType.Type.AVERAGE_CADENCE) { v -> _state.update { it.copy(rideCadence = v?.takeIf { c -> c > 0 }) } }
        _state.update { it.copy(cadTile = store.cadTile) }
        collectInt(DataType.Type.CALORIES) { v -> onCalories(v) }
        collectInt(DataType.Type.MAX_HR) { v -> _state.update { it.copy(rideMaxHr = v) } }
        collectInt(DataType.Type.MAX_HR_LAP) { v -> _state.update { it.copy(lapMaxHr = v) } }
        collectInt(DataType.Type.MAX_POWER_LAP) { v -> _state.update { it.copy(lapMaxPower = v) } }
        scope.launch { store.infoZoneColors.collect { on -> _state.update { it.copy(infoZoneColors = on) } } }
        scope.launch { store.freeLastLap.collect { on -> _state.update { it.copy(freeLastLap = on) } } }
        scope.launch {
            karoo.streamDataFlow(DataType.Type.SPEED).collect { s -> _state.update { it.copy(speedMs = s.single()) } }
        }
        scope.launch { store.leftTile.collect { t -> _state.update { it.copy(leftTile = t) } } }
        scope.launch { store.rightTile.collect { t -> _state.update { it.copy(rightTile = t) } } }
        scope.launch {
            store.plan.collect { plan ->
                // The running workout changed on Stride (a sync on the Workouts page mid-ride):
                // keep riding the version that's running (its time, averages and summary carry
                // on); the new one loads when the ride ends.
                val st = _state.value
                if (plan != null && st.plan?.id == plan.id && !st.rideIdle && !st.waiting && !st.finished) {
                    Timber.i("Workout ${plan.name} changed on Stride: the running version carries on until the ride ends")
                    heldPlan = plan
                    return@collect
                }
                heldPlan = null
                loadPlan(plan)
            }
        }
        scope.launch { tickLoop() }
        scope.launch { store.karooStyle.collect { on -> _state.update { it.copy(karooStyle = on) } } }
        scope.launch { store.appearance.collect { a -> _state.update { it.copy(appearance = a) } } }
        _state.update { it.copy(wattsMode = store.wattsMode, targetShowsRange = store.targetShowsRange, lapShowsNp = store.lapShowsNp, hrShowsLap = store.hrShowsLap, clockShowsElapsed = store.clockShowsElapsed, freeClockShowsRide = store.freeClockShowsRide, freeChartSpan = store.freeChartSpan, freePowerTile = store.freePowerTile, freeHrTile = store.freeHrTile, leftTileIndex = store.leftTileIndex, rightTileIndex = store.rightTileIndex, freeFocus = store.freeFocus) }
    }

    /** Today's intensity in % (targets and ERG follow it). */
    fun setIntensity(pct: Int) {
        if (_state.value.intensityPct != pct) _state.update { it.copy(intensityPct = pct) }
    }

    /** Whether the trainer is in ERG at the target (shown as "Cel · ERG"). */
    fun setErgActive(active: Boolean) {
        if (_state.value.ergActive != active) _state.update { it.copy(ergActive = active) }
    }

    /** The trainer is connected for ERG ("ERG gotowy" before START). */
    fun setErgConnected(up: Boolean) {
        if (_state.value.ergConnected != up) _state.update { it.copy(ergConnected = up) }
    }

    /** The active profile is a trainer profile: the Karoo's start button starts the workout too. */
    fun setIndoor(indoor: Boolean) {
        if (_state.value.indoor != indoor) _state.update { it.copy(indoor = indoor) }
    }

    /** The trainer sends the Karoo's power on a profile without ERG (start-screen hint). */
    fun setTrainerOutdoor(on: Boolean) {
        if (_state.value.trainerOutdoor != on) _state.update { it.copy(trainerOutdoor = on) }
    }

    /** The ride's rating, shown with "Workout complete". */
    fun setRatingSummary(summary: String?) {
        _state.update { it.copy(ratingSummary = summary) }
    }

    fun stop() {
        saveProgress()
        scope.cancel()
    }

    /**
     * ⏭ ([delta] +1) / ⏮ (-1): move the jump target one stop. Stops, in order:
     * …, previous intervals, "restart the current interval", "stay" (current, nothing happens),
     * next intervals, …  Nothing moves until "Confirm move" (the choice cancels itself after
     * [SELECT_TIMEOUT_MS]); then the 5 s countdown runs. A tap on the countdown starts the chosen
     * interval right away, its ✕ cancels.
     *
     * [fromRemote]: a remote button press confirms by itself after [AUTO_CONFIRM_SECONDS] (each
     * press starts the wait over). On-screen taps still need "Confirm move".
     */
    fun requestJump(delta: Int, fromRemote: Boolean = false) {
        scope.launch {
            val st = _state.value
            if (st.plan == null) return@launch
            // Before START: ⏮ / ⏭ pick the interval to start at (round at the ends); they also
            // cancel a start countdown.
            if (st.waiting) {
                if (countdownJob?.isActive == true) {
                    cancelCountdown()
                    beep(CANCEL_TONE)
                    return@launch
                }
                val index = Math.floorMod(st.stepIndex + delta, st.stepCount)
                elapsedInStepMs = 0
                _state.update { it.copy(stepIndex = index, elapsedInStepSec = 0) }
                return@launch
            }
            // ⏭ on the last interval: end the workout early, after a second tap to confirm.
            if (delta > 0 && !st.hasNext && !st.finished && selectionPos == null && countdownJob?.isActive != true) {
                if (st.finishArmed) {
                    finishArmJob?.cancel()
                    finishWorkout()
                } else {
                    _state.update { it.copy(finishArmed = true) }
                    finishArmJob = scope.launch {
                        delay(FINISH_CONFIRM_MS)
                        _state.update { it.copy(finishArmed = false) }
                    }
                }
                return@launch
            }
            if (countdownJob?.isActive == true) {
                jumpNow()
                return@launch
            }
            val stops = jumpStops(st.stepIndex, st.stepCount)
            val stay = stops.indexOf(st.stepIndex * 2)
            val from = selectionPos?.let { stops.indexOf(it) }?.takeIf { it >= 0 } ?: stay
            val to = (from + delta).coerceIn(0, stops.lastIndex)
            Timber.i("Jump tap delta=$delta current=${st.stepIndex} selection=$selectionPos from=${stops[from]} to=${stops[to]}")
            if (to == stay) {
                cancelSelection() // back where we are: nothing happens
            } else if (to != from || selectionPos == null) {
                select(stops[to])
                if (fromRemote) startAutoConfirm() else stopAutoConfirm()
            } else if (fromRemote) {
                startAutoConfirm() // pressed again at the end of the list: wait starts over
            }
        }
    }

    /** Tap on the middle of the box while choosing: never mind, stay where we are. */
    fun cancelSelection() {
        scope.launch {
            Timber.i("Selection cancelled")
            stopAutoConfirm()
            selectJob?.cancel()
            selectJob = null
            selectionPos = null
            _state.update { it.copy(selectTarget = null, selectRestart = false, selectProgress = 0) }
        }
    }

    /** Tap on the countdown: skip the rest of it and start the chosen interval now. */
    fun jumpNow() {
        scope.launch {
            // Tap on the start countdown: start right away.
            if (_state.value.waiting && countdownJob?.isActive == true) {
                countdownJob?.cancel()
                countdownJob = null
                beginWorkout()
                return@launch
            }
            Timber.i("Jump now tapped (countdown running: ${countdownJob?.isActive})")
            val target = _state.value.jumpTarget ?: return@launch
            if (countdownJob?.isActive != true) return@launch
            countdownJob?.cancel()
            countdownJob = null
            goToStep(target, natural = false)
        }
    }

    /** Positions: interval i is 2·i; "restart current" is 2·current − 1. */
    private fun jumpStops(current: Int, count: Int): List<Int> =
        (0 until count).flatMap { i -> if (i == current) listOf(2 * i - 1, 2 * i) else listOf(2 * i) }

    private fun select(pos: Int) {
        Timber.i("Select pos=$pos")
        moveCancelledJob?.cancel()
        moveCancelledJob = null
        _state.update { it.copy(moveCancelled = false) }
        selectionPos = pos
        val target = (pos + 1) / 2
        val restart = pos % 2 != 0
        _state.update { it.copy(selectTarget = target, selectRestart = restart, selectProgress = 1) }
        // Nothing moves until "Confirm move". Untouched, the choice quietly cancels.
        selectJob?.cancel()
        selectJob = scope.launch {
            delay(SELECT_TIMEOUT_MS)
            Timber.i("Selection timed out")
            stopAutoConfirm()
            selectJob = null
            selectionPos = null
            _state.update { it.copy(selectTarget = null, selectRestart = false, selectProgress = 0) }
        }
    }

    /** Remote choice: fill "Confirm move" over [AUTO_CONFIRM_SECONDS], then confirm it. */
    private fun startAutoConfirm() {
        autoConfirmJob?.cancel()
        autoConfirmJob = scope.launch {
            for (n in AUTO_CONFIRM_SECONDS downTo 1) {
                _state.update { it.copy(autoConfirmLeft = n) }
                delay(1000)
            }
            autoConfirmJob = null
            val target = _state.value.selectTarget ?: return@launch
            Timber.i("Selection auto-confirmed -> countdown to ${target + 1}")
            clearSelection()
            startCountdown(target)
        }
    }

    private fun stopAutoConfirm() {
        autoConfirmJob?.cancel()
        autoConfirmJob = null
        _state.update { it.copy(autoConfirmLeft = null) }
    }

    /** "Confirm move": lock in the chosen interval and start the 5 s countdown. */
    fun confirmSelection() {
        scope.launch {
            val target = _state.value.selectTarget ?: return@launch
            Timber.i("Selection confirmed -> countdown to ${target + 1}")
            clearSelection()
            startCountdown(target)
        }
    }

    /** ✕ next to "Confirm move": drop the choice, nothing moves, show "Move cancelled" for a moment. */
    fun cancelMove() {
        scope.launch {
            if (_state.value.selectTarget == null) return@launch
            Timber.i("Move cancelled")
            clearSelection()
            beep(CANCEL_TONE)
            showMoveCancelled()
        }
    }

    /** Tap on "Move cancelled": hide it right away. */
    fun dismissMoveCancelled() {
        scope.launch {
            moveCancelledJob?.cancel()
            moveCancelledJob = null
            _state.update { it.copy(moveCancelled = false) }
        }
    }

    /** Tap on the free-ride power chart: whole ride → 60 → 20 → 5 min → whole ride. */
    fun toggleFreeChart() {
        scope.launch {
            val span = (_state.value.freeChartSpan + 1) % PowerHistory.SPANS.size
            store.freeChartSpan = span
            _state.update { it.copy(freeChartSpan = span) }
        }
    }

    /** Tap on the interval clock: time left (−1:35) ↔ time in the interval (3:25). */
    fun toggleClock() {
        scope.launch {
            val up = !_state.value.clockShowsElapsed
            store.clockShowsElapsed = up
            _state.update { it.copy(clockShowsElapsed = up) }
        }
    }

    /**
     * Free ride, tap on the top row: the big number goes on to the next metric (power → cadence →
     * speed → heart rate → power). One with no reading right now (no sensor) is skipped.
     */
    fun cycleFreeFocus() {
        scope.launch {
            val st = _state.value
            var f = st.freeFocus.next()
            while (f != FreeFocus.POWER && when (f) {
                    FreeFocus.CADENCE -> (st.cadence ?: 0) <= 0
                    FreeFocus.SPEED -> st.speedMs == null
                    FreeFocus.HEART_RATE -> (st.heartRate ?: 0) <= 0
                    FreeFocus.POWER -> false
                }
            ) {
                f = f.next()
            }
            store.freeFocus = f
            _state.update { it.copy(freeFocus = f) }
        }
    }

    /** Tap on the free-ride clock: the lap's time ↔ the ride's time. */
    fun toggleFreeClock() {
        scope.launch {
            val ride = !_state.value.freeClockShowsRide
            store.freeClockShowsRide = ride
            _state.update { it.copy(freeClockShowsRide = ride) }
        }
    }

    /** Tap on the lap tile: switch between the lap average and lap NP. */
    fun toggleLapNp() {
        scope.launch {
            val np = !_state.value.lapShowsNp
            store.lapShowsNp = np
            _state.update { it.copy(lapShowsNp = np) }
        }
    }

    /** Tap on a tile set in Settings: its next metric. */
    fun cycleTile(left: Boolean) {
        scope.launch {
            val st = _state.value
            val list = (if (left) st.leftTile else st.rightTile) ?: return@launch
            if (list.size < 2) return@launch
            if (left) {
                val i = (st.leftTileIndex + 1) % list.size
                store.leftTileIndex = i
                _state.update { it.copy(leftTileIndex = i) }
            } else {
                val i = (st.rightTileIndex + 1) % list.size
                store.rightTileIndex = i
                _state.update { it.copy(rightTileIndex = i) }
            }
        }
    }

    /** ⓘ: open or close the whole workout so far. */
    fun toggleInfo() {
        scope.launch {
            val open = !_state.value.infoOpen
            _state.update { it.copy(infoOpen = open, infoShowsRide = false, live = if (open) liveNow() else it.live) }
        }
    }

    /** ⓘ without a workout: tap switches between the current lap and the whole ride. */
    fun toggleInfoScope() {
        scope.launch { _state.update { it.copy(infoShowsRide = !it.infoShowsRide) } }
    }

    /** Free ride: tap on the power tile: lap avg → lap NP → ride avg → ride NP → IF → TSS → drift. */
    fun toggleFreePower() {
        scope.launch {
            val v = (_state.value.freePowerTile + 1) % FREE_POWER_VALUES
            store.freePowerTile = v
            _state.update { it.copy(freePowerTile = v) }
        }
    }

    /** Tap on the cadence tile: cadence now → lap average → ride average. */
    fun toggleCadTile() {
        scope.launch {
            val v = (_state.value.cadTile + 1) % 3
            store.cadTile = v
            _state.update { it.copy(cadTile = v) }
        }
    }

    /** Free ride: tap on the HR tile: heart rate now → lap avg → ride avg → drift (Pw:HR). */
    fun toggleFreeHr() {
        scope.launch {
            val v = (_state.value.freeHrTile + 1) % FREE_HR_VALUES
            store.freeHrTile = v
            _state.update { it.copy(freeHrTile = v) }
        }
    }

    /** Free ride: tap on the HR tile switches between the current heart rate and the lap's average. */
    fun toggleLapHr() {
        scope.launch {
            val lap = !_state.value.hrShowsLap
            store.hrShowsLap = lap
            _state.update { it.copy(hrShowsLap = lap) }
        }
    }

    /** Tap on the Target tile: switch between the target and the target range. */
    fun toggleTargetView() {
        scope.launch {
            val range = !_state.value.targetShowsRange
            store.targetShowsRange = range
            _state.update { it.copy(targetShowsRange = range) }
        }
    }

    private fun showMoveCancelled() {
        moveCancelledJob?.cancel()
        _state.update { it.copy(moveCancelled = true) }
        moveCancelledJob = scope.launch {
            delay(MOVE_CANCELLED_MS)
            moveCancelledJob = null
            _state.update { it.copy(moveCancelled = false) }
        }
    }

    /**
     * Pauses or resumes the interval timer (e.g. for traffic) so the time left in the interval
     * is kept. The ride keeps recording and the lap average keeps counting. Pausing the ride
     * itself (Karoo's own pause) also stops the interval timer.
     */
    fun togglePause() {
        scope.launch {
            // Before START, the play button (and the remote's pause / resume) starts the workout:
            // a 5 s countdown, and a second tap cancels it.
            if (_state.value.waiting) {
                if (countdownJob?.isActive == true) {
                    cancelCountdown()
                    beep(CANCEL_TONE)
                } else {
                    // On a trainer profile with no ride yet, ▶ also starts the Karoo's ride, as its
                    // start button would (only with no ride at all: on a recording or paused ride
                    // that button would pause or resume it instead).
                    if (_state.value.indoor && _state.value.rideIdle) {
                        Timber.i("Starting the Karoo ride with the workout")
                        rideStartsWithWorkout = true
                        karoo.dispatch(PerformHardwareAction.BottomRightPress)
                    }
                    startCountdown(_state.value.stepIndex)
                }
                return@launch
            }
            val nowPaused = !_state.value.workoutPaused
            if (nowPaused) {
                cancelCountdown()
                clearSelection()
            }
            _state.update { it.copy(workoutPaused = nowPaused) }
            beep(if (nowPaused) CANCEL_TONE else GO_TONE)
            Timber.i("Workout ${if (nowPaused) "paused" else "resumed"}")
        }
    }

    private fun loadPlan(plan: WorkoutPlan?) {
        cancelCountdown()
        resetLap()
        val (index, elapsedSec) = plan?.let { store.restoreProgress(it) } ?: (0 to 0)
        elapsedInStepMs = elapsedSec * 1000L
        resetTotals()
        // A workout picked fresh waits for START; one resumed mid-way (app restarted in a ride)
        // carries on.
        val waiting = plan != null && index == 0 && elapsedSec == 0
        _state.update {
            it.copy(plan = plan, stepIndex = index, elapsedInStepSec = elapsedSec, finished = false, lapAvg = null, workoutPaused = false, waiting = waiting, summary = null)
        }
        Timber.i("Loaded workout ${plan?.name} at step $index + ${elapsedSec}s")
    }

    private fun resetToStart() {
        val st = _state.value
        if (st.plan == null || (st.stepIndex == 0 && elapsedInStepMs == 0L && !st.finished && !st.workoutPaused && st.waiting)) return
        cancelCountdown()
        resetLap()
        elapsedInStepMs = 0
        store.clearProgress()
        resetTotals()
        _state.update { it.copy(stepIndex = 0, elapsedInStepSec = 0, finished = false, lapAvg = null, workoutPaused = false, waiting = true, summary = null) }
        Timber.i("No ride active: workout reset to the first interval, waiting for START")
    }

    private suspend fun tickLoop() {
        lastTick = SystemClock.elapsedRealtime()
        var sinceSave = 0L
        while (scope.isActive) {
            delay(TICK_MS)
            val now = SystemClock.elapsedRealtime()
            val dt = now - lastTick
            lastTick = now
            val st = _state.value
            // Heart rate drift: one sample of power and heart rate a second, on the clock (the
            // Karoo doesn't send a power reading every second, e.g. steady ERG watts).
            sinceDrift += dt
            if (sinceDrift >= 1000) {
                sinceDrift -= 1000
                sampleDrift(st)
            }
            // ⓘ open: its numbers about once a second
            sinceLive += dt
            if (st.infoOpen && sinceLive >= 1000) {
                sinceLive = 0
                _state.update { it.copy(live = liveNow()) }
            }
            val step = st.currentStep ?: continue
            if (!recording || st.finished || st.workoutPaused || st.waiting) continue
            workoutMs += dt

            val before = (step.durationSec * 1000L - elapsedInStepMs) / 1000
            elapsedInStepMs += dt
            val remainingMs = step.durationSec * 1000L - elapsedInStepMs
            val after = remainingMs / 1000

            // Warn with short beeps in the last 3 seconds, unless a jump countdown is beeping already.
            if (st.intervalEndAlert.beeps && countdownJob?.isActive != true && after != before && after in 1..3) beep(WARN_TONE)

            if (remainingMs <= 0) {
                if (st.hasNext) {
                    goToStep(st.stepIndex + 1, natural = true)
                } else {
                    finishWorkout()
                }
            } else {
                _state.update { it.copy(elapsedInStepSec = (elapsedInStepMs / 1000).toInt()) }
            }

            sinceSave += dt
            if (sinceSave >= SAVE_EVERY_MS) {
                sinceSave = 0
                saveProgress()
            }
        }
    }

    private fun startCountdown(target: Int) {
        countdownJob = scope.launch {
            for (n in COUNTDOWN_SECONDS downTo 1) {
                _state.update { it.copy(countdown = n, jumpTarget = target) }
                // With the screen showing, it beeps when the number appears; otherwise beep here.
                if (viewsActive.get() == 0) beep(TICK_TONE)
                delay(1000)
            }
            countdownJob = null
            if (_state.value.waiting) beginWorkout() else goToStep(target, natural = false)
        }
    }

    /** START (after its countdown): the workout's clock runs from the chosen interval. */
    private fun beginWorkout() {
        Timber.i("Workout started at step ${_state.value.stepIndex + 1}")
        elapsedInStepMs = 0
        resetLap()
        resetTotals()
        _state.update { it.copy(waiting = false, countdown = null, jumpTarget = null, elapsedInStepSec = 0) }
        // The first interval gets its own lap, except when the ride started with this countdown:
        // then the countdown's 5 s would be a lap of their own (they count in the first interval's).
        if (!rideStartsWithWorkout) karoo.dispatch(MarkLap)
        rideStartsWithWorkout = false
        // A short rising tune.
        karoo.dispatch(PlayBeepPattern(listOf(PlayBeepPattern.Tone(1000, 120), PlayBeepPattern.Tone(null, 60), PlayBeepPattern.Tone(1500, 120), PlayBeepPattern.Tone(null, 60), PlayBeepPattern.Tone(2000, 250))))
        saveProgress()
    }

    /** Running for the summary: started, not finished, ride recording, workout not paused. */
    private fun workoutRunning(): Boolean {
        val st = _state.value
        return recording && st.workoutLoaded && !st.waiting && !st.finished && !st.workoutPaused
    }

    private var workoutMs = 0L
    private var cadSum = 0.0
    private var cadSamples = 0
    private var maxPower = 0
    /**
     * The ride's calories when the workout started (its own calories are what's added since).
     * Null until the Karoo gives a value: see [onCalories].
     */
    private var caloriesAtStart: Int? = null
    private var sinceLive = 0L
    private var sinceDrift = 0L

    /** One second of riding for the heart rate drift: of the workout while it runs, of the ride while recording. */
    private fun sampleDrift(st: ScreenState) {
        val watts = st.power ?: return
        val hr = st.heartRate?.takeIf { it > 0 } ?: return
        if (!recording) return
        rideDrift.add(watts.toDouble(), hr.toDouble())
        lapDrift.add(watts.toDouble(), hr.toDouble())
        if (workoutRunning()) workoutDrift.add(watts.toDouble(), hr.toDouble())
        // To 0.1 %, so the state only changes when the shown number does.
        _state.update {
            it.copy(
                workoutDriftPct = workoutDrift.value()?.let { d -> Math.round(d * 10) / 10.0 },
                rideDriftPct = rideDrift.value()?.let { d -> Math.round(d * 10) / 10.0 },
                lapDriftPct = lapDrift.value()?.let { d -> Math.round(d * 10) / 10.0 },
            )
        }
    }
    private var powerSum = 0.0
    private var powerSamples = 0
    private var hrSum = 0.0
    private var hrSamples = 0
    private val workoutNp = LapNp()
    /** Heart rate drift of the workout (summary, ⓘ, tile) and of the whole ride (free ride). */
    private val workoutDrift = Drift()
    private val rideDrift = Drift()
    private val lapDrift = Drift()

    /**
     * The Karoo's ride calories. When it had no value yet as the workout started (the ride not
     * recording yet, or the app just restarted), the start is set by the first value: that value
     * itself while the workout hasn't run yet, else 0 (calories the ride didn't have yet are all
     * the workout's). Before, the start then followed the current value and the tile stayed at 0.
     */
    private fun onCalories(v: Int?) {
        if (v != null && caloriesAtStart == null) caloriesAtStart = if (workoutMs == 0L) v else 0
        _state.update { it.copy(calories = v, lapCaloriesStart = it.lapCaloriesStart ?: v) }
    }

    private fun resetTotals() {
        workoutMs = 0
        cadSum = 0.0
        cadSamples = 0
        maxPower = 0
        caloriesAtStart = _state.value.calories
        powerSum = 0.0
        powerSamples = 0
        hrSum = 0.0
        hrSamples = 0
        workoutNp.reset()
        workoutDrift.reset()
        _state.update { it.copy(workoutDriftPct = null) }
    }

    /** The workout so far (ⓘ). */
    private fun liveNow() = WorkoutLive(
        timeSec = (workoutMs / 1000).toInt(),
        avgPower = if (powerSamples > 0) (powerSum / powerSamples).roundToInt() else null,
        np = workoutNp.value,
        avgHr = if (hrSamples > 0) (hrSum / hrSamples).roundToInt() else null,
        avgCadence = if (cadSamples > 0) (cadSum / cadSamples).roundToInt() else null,
        maxPower = maxPower.takeIf { it > 0 },
        calories = _state.value.calories?.let { now -> caloriesAtStart?.let { (now - it).coerceAtLeast(0) } },
        driftPct = workoutDrift.value(),
    )

    private fun summaryNow() = WorkoutSummary(
        timeSec = (workoutMs / 1000).toInt(),
        avgPower = if (powerSamples > 0) (powerSum / powerSamples).roundToInt() else null,
        np = workoutNp.value,
        avgHr = if (hrSamples > 0) (hrSum / hrSamples).roundToInt() else null,
        driftPct = workoutDrift.value(),
    )

    private fun goToStep(index: Int, natural: Boolean) {
        // A step change (natural or not) clears any pending jump, so a forward jump that was
        // counting down when the interval ended doesn't skip the interval we just entered.
        if (natural) {
            cancelCountdown()
            clearSelection()
        }
        Timber.i("Step ${_state.value.stepIndex + 1} -> ${index + 1} (natural=$natural)")
        elapsedInStepMs = 0
        resetLap()
        _state.update {
            it.copy(stepIndex = index, elapsedInStepSec = 0, finished = false, lapAvg = null, countdown = null, jumpTarget = null)
        }
        karoo.dispatch(MarkLap) // one lap per interval in the ride file
        beep(GO_TONE)
        saveProgress()
    }

    private fun clearSelection() {
        stopAutoConfirm()
        selectJob?.cancel()
        selectJob = null
        selectionPos = null
        _state.update { it.copy(selectTarget = null, selectRestart = false, selectProgress = 0) }
    }

    private fun cancelCountdown() {
        // A start countdown called off: the next START gets its lap again.
        if (_state.value.waiting) rideStartsWithWorkout = false
        countdownJob?.cancel()
        countdownJob = null
        _state.update { it.copy(countdown = null, jumpTarget = null) }
    }

    private fun resetLap() {
        lapSum = 0.0
        lapSamples = 0
        lapNp.reset()
        _state.update { it.copy(lapNp = null) }
    }

    private fun onPower(watts: Double?) {
        val st = _state.value
        // The lap average keeps counting while the workout is paused; only the interval timer stops.
        if (watts != null && workoutRunning()) {
            powerSum += watts
            powerSamples++
            maxPower = maxOf(maxPower, watts.roundToInt())
            st.cadence?.takeIf { it > 0 }?.let { c -> cadSum += c; cadSamples++ }
            workoutNp.add(SystemClock.elapsedRealtime(), watts)
        }
        if (watts != null && recording && st.workoutLoaded && !st.finished) {
            lapSum += watts
            lapSamples++
            lapNp.add(SystemClock.elapsedRealtime(), watts)
        }
        if (watts != null && recording) {
            freeLapNp.add(SystemClock.elapsedRealtime(), watts)
            PowerHistory.add(watts) // the free-ride power chart
        }
        _state.update {
            it.copy(
                power = watts?.roundToInt(),
                lapAvg = if (lapSamples > 0) (lapSum / lapSamples).roundToInt() else it.lapAvg,
                lapNp = lapNp.value,
                freeLapNp = freeLapNp.value,
            )
        }
    }

    private fun saveProgress() {
        val st = _state.value
        val plan = st.plan ?: return
        if (!st.finished) store.saveProgress(plan, st.stepIndex, st.elapsedInStepSec)
    }

    private fun collectInt(dataTypeId: String, divideBy: Int = 1, onValue: (Int?) -> Unit) {
        scope.launch {
            karoo.streamDataFlow(dataTypeId).collect { s -> onValue(s.single()?.let { (it / divideBy).roundToInt() }) }
        }
    }

    private fun beep(tone: PlayBeepPattern.Tone) {
        karoo.dispatch(PlayBeepPattern(listOf(tone)))
    }

    companion object {
        const val COUNTDOWN_SECONDS = 5
        /** Values the free-ride power tile goes through. */
        private const val FREE_POWER_VALUES = 7
        /** Values the free-ride HR tile goes through (now, lap, ride, drift). */
        private const val FREE_HR_VALUES = 4
        /** A choice made with a remote button confirms itself after this many seconds. */
        const val AUTO_CONFIRM_SECONDS = 5
        /** An unconfirmed jump choice cancels itself after this long. */
        private const val SELECT_TIMEOUT_MS = 10_000L
        /** How long "Move cancelled" shows. */
        private const val MOVE_CANCELLED_MS = 3_000L
        private const val TICK_MS = 100L
        private const val SAVE_EVERY_MS = 15_000L

        private val TICK_TONE = PlayBeepPattern.Tone(frequency = 2000, durationMs = 100)
        private val WARN_TONE = PlayBeepPattern.Tone(frequency = 1500, durationMs = 80)
        /** How long the "tap ⏭ again to end the workout" prompt waits. */
        private const val FINISH_CONFIRM_MS = 4_000L
        private val GO_TONE = PlayBeepPattern.Tone(frequency = 3000, durationMs = 400)
        private val CANCEL_TONE = PlayBeepPattern.Tone(frequency = 1000, durationMs = 200)
    }
}
