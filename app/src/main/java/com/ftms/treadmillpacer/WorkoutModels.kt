package com.ftms.treadmillpacer

import java.util.Calendar
import java.util.Locale

data class WorkoutStep(
    val name: String,
    val type: String,
    val durationSec: Int,
    val speedKmh: Double,
    val inclinePct: Double
)

data class WorkoutPreset(
    val id: String,
    val day: String,
    val name: String,
    val note: String,
    val steps: List<WorkoutStep>,
    val isBuiltIn: Boolean = true,
    val isModifiedBuiltIn: Boolean = false
) {
    val totalDurationSec: Int
        get() = steps.sumOf { it.durationSec }

    val peakSpeed: Double
        get() = steps.maxOfOrNull { it.speedKmh } ?: 0.0

    val peakIncline: Double
        get() = steps.maxOfOrNull { it.inclinePct } ?: 0.0
}

data class AppSettings(
    val maxSpeedCap: Double = 18.0,
    val maxInclineCap: Double = 15.0,
    val warnLeadSec: Int = 5,
    val keepManualOffsetAcrossSteps: Boolean = false
)

object WorkoutCatalog {
    const val HARD_MIN_SPEED = 1.0
    const val HARD_MAX_SPEED = 22.0
    const val CONSOLE_FALLBACK_MAX_SPEED = 16.0
    const val HARD_MIN_INCLINE = 0.0
    const val HARD_MAX_INCLINE = 15.0

    val FILTER_KEYS = listOf("ALL", "CUSTOM", "MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")
    val TAG_OPTIONS = listOf("CUSTOM", "MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")

    fun todayKey(): String {
        return when (Calendar.getInstance().get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "MON"
            Calendar.TUESDAY -> "TUE"
            Calendar.WEDNESDAY -> "WED"
            Calendar.THURSDAY -> "THU"
            Calendar.FRIDAY -> "FRI"
            Calendar.SATURDAY -> "SAT"
            else -> "SUN"
        }
    }

    fun inferStepType(name: String, speed: Double, incline: Double): String {
        val low = name.lowercase(Locale.US)
        return when {
            low.contains("warm") -> "warmup"
            low.contains("cool") -> "cooldown"
            low.contains("sprint") || low.contains("fast") || speed >= 13.0 -> "sprint"
            low.contains("steady") || low.contains("cruise") || (speed >= 9.0 && speed < 13.0) -> "steady"
            low.contains("climb") || low.contains("peak") || low.contains("grind") || incline >= 4.0 -> "climb"
            else -> "walk"
        }
    }

    fun buildAutoNote(steps: List<WorkoutStep>): String {
        val total = steps.sumOf { it.durationSec }
        val minSpd = steps.minOfOrNull { it.speedKmh } ?: 0.0
        val maxSpd = steps.maxOfOrNull { it.speedKmh } ?: 0.0
        val maxInc = steps.maxOfOrNull { it.inclinePct } ?: 0.0
        val spdPart = if (minSpd == maxSpd) {
            String.format(Locale.US, "%.1f km/h", maxSpd)
        } else {
            String.format(Locale.US, "%.1f–%.1f km/h", minSpd, maxSpd)
        }
        return "${formatDurationShort(total)} • ${steps.size} steps • $spdPart • up to ${String.format(Locale.US, "%.1f", maxInc)}%"
    }

    private fun buildIntervals(
        warmupSec: Int, warmupSpd: Double, warmupInc: Double,
        rounds: Int,
        workSec: Int, workSpd: Double, workInc: Double,
        restSec: Int, restSpd: Double, restInc: Double,
        coolSec: Int, coolSpd: Double, coolInc: Double
    ): List<WorkoutStep> {
        val list = mutableListOf<WorkoutStep>()
        list.add(WorkoutStep("Warm-up", "warmup", warmupSec, warmupSpd, warmupInc))
        for (i in 1..rounds) {
            list.add(WorkoutStep("Sprint $i/$rounds", "sprint", workSec, workSpd, workInc))
            list.add(WorkoutStep("Walk $i/$rounds", "recovery", restSec, restSpd, restInc))
        }
        list.add(WorkoutStep("Cool-down", "cooldown", coolSec, coolSpd, coolInc))
        return list
    }

    val DEFAULT_PRESETS: List<WorkoutPreset> = listOf(
        WorkoutPreset(
            id = "mon_heavy_incline",
            day = "MON",
            name = "Heavy Incline Climb",
            note = "30m • 6.0 km/h • 6% -> 8% -> 10% -> 8% -> 6%",
            steps = listOf(
                WorkoutStep("Warm-up 6%", "warmup", 180, 6.0, 6.0),
                WorkoutStep("Climb 8%", "climb", 480, 6.0, 8.0),
                WorkoutStep("Peak 10%", "climb", 600, 6.0, 10.0),
                WorkoutStep("Hold 8%", "climb", 360, 6.0, 8.0),
                WorkoutStep("Cool-down 6%", "cooldown", 180, 6.0, 6.0)
            )
        ),
        WorkoutPreset(
            id = "tue_brisk_walk",
            day = "TUE",
            name = "Brisk Active Walk",
            note = "20m • 6.0 km/h • 3% -> 5% -> 3%",
            steps = listOf(
                WorkoutStep("Warm-up 3%", "warmup", 180, 6.0, 3.0),
                WorkoutStep("Brisk 5%", "climb", 840, 6.0, 5.0),
                WorkoutStep("Cool-down 3%", "cooldown", 180, 6.0, 3.0)
            )
        ),
        WorkoutPreset(
            id = "wed_intervals_14k",
            day = "WED",
            name = "14.0 km/h Speed Intervals",
            note = "20m • 3m 8.0 -> 6x(1m 14.0 @ 1% / 1.5m 6.0 @ 2%) -> 2m 6.0",
            steps = buildIntervals(180, 8.0, 1.0, 6, 60, 14.0, 1.0, 90, 6.0, 2.0, 120, 6.0, 1.0)
        ),
        WorkoutPreset(
            id = "thu_hill_pyramid",
            day = "THU",
            name = "Hill Pyramid Walk",
            note = "30m • 6.0 km/h • 5% -> 8% -> 10% -> 8% -> 5%",
            steps = listOf(
                WorkoutStep("Warm-up 5%", "warmup", 240, 6.0, 5.0),
                WorkoutStep("Climb 8%", "climb", 360, 6.0, 8.0),
                WorkoutStep("Peak 10%", "climb", 600, 6.0, 10.0),
                WorkoutStep("Descend 8%", "climb", 360, 6.0, 8.0),
                WorkoutStep("Cool-down 5%", "cooldown", 240, 6.0, 5.0)
            )
        ),
        WorkoutPreset(
            id = "fri_recovery_walk",
            day = "FRI",
            name = "Recovery Incline Walk",
            note = "20m • 6.0 km/h • 2% -> 4% -> 2%",
            steps = listOf(
                WorkoutStep("Warm-up 2%", "warmup", 240, 6.0, 2.0),
                WorkoutStep("Easy 4%", "walk", 720, 6.0, 4.0),
                WorkoutStep("Cool-down 2%", "cooldown", 240, 6.0, 2.0)
            )
        ),
        WorkoutPreset(
            id = "sat_steady_run",
            day = "SAT",
            name = "Steady Aerobic Run",
            note = "20m • 2m 6.0 -> 16m 11.0 @ 1% -> 2m 6.0",
            steps = listOf(
                WorkoutStep("Warm-up", "warmup", 120, 6.0, 1.0),
                WorkoutStep("Steady Run", "steady", 960, 11.0, 1.0),
                WorkoutStep("Cool-down", "cooldown", 120, 6.0, 1.0)
            )
        ),
        WorkoutPreset(
            id = "sun_fatburn_walk",
            day = "SUN",
            name = "Easy Fat-Burn Walk",
            note = "20m • 6.0 km/h • 3% -> 5% -> 3%",
            steps = listOf(
                WorkoutStep("Warm-up 3%", "warmup", 180, 6.0, 3.0),
                WorkoutStep("Fat-Burn 5%", "climb", 840, 6.0, 5.0),
                WorkoutStep("Cool-down 3%", "cooldown", 180, 6.0, 3.0)
            )
        ),
        WorkoutPreset(
            id = "preset_race_intervals",
            day = "CUSTOM",
            name = "16.0 km/h Race Intervals",
            note = "3m 8.0 -> 1m 15.5 @ 1% -> 1m 16.0 @ 3% -> 50s 16.5 @ 0% -> 3m 6.0",
            steps = listOf(
                WorkoutStep("Warm-up", "warmup", 180, 8.0, 1.0),
                WorkoutStep("Flat Push", "sprint", 60, 15.5, 1.0),
                WorkoutStep("Uphill Surge", "sprint", 60, 16.0, 3.0),
                WorkoutStep("Fast Finish", "sprint", 50, 16.5, 0.0),
                WorkoutStep("Cool-down", "cooldown", 180, 6.0, 1.0)
            )
        ),
        WorkoutPreset(
            id = "preset_steep_grinder",
            day = "CUSTOM",
            name = "Max 10% Steep Grinder",
            note = "25m • 2m 5% -> 20m 10% -> 3m 3% @ 6.0 km/h",
            steps = listOf(
                WorkoutStep("Warm-up 5%", "warmup", 120, 6.0, 5.0),
                WorkoutStep("Grind 10%", "climb", 1200, 6.0, 10.0),
                WorkoutStep("Cool-down 3%", "cooldown", 180, 6.0, 3.0)
            )
        ),
        WorkoutPreset(
            id = "preset_speed_ramp",
            day = "CUSTOM",
            name = "Quick 10m Speed Ramp",
            note = "10m • Ramp 6.0 -> 10.0 -> 14.0 km/h @ 1%",
            steps = listOf(
                WorkoutStep("Ramp 6.0", "warmup", 180, 6.0, 1.0),
                WorkoutStep("Cruise 10.0", "steady", 180, 10.0, 1.0),
                WorkoutStep("Fast 14.0", "sprint", 120, 14.0, 1.0),
                WorkoutStep("Cool-down", "cooldown", 120, 6.0, 1.0)
            )
        )
    )

    fun formatTime(totalSec: Double): String {
        val s = kotlin.math.ceil(totalSec).toInt().coerceAtLeast(0)
        val mins = s / 60
        val secs = s % 60
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }

    fun formatDurationShort(totalSec: Int): String {
        val mins = totalSec / 60
        val secs = totalSec % 60
        return if (secs > 0) "${mins}m ${secs}s" else "${mins}m"
    }

    fun formatSpokenNumber(v: Double): String {
        val r = kotlin.math.round(v * 10.0) / 10.0
        return if (r == r.toInt().toDouble()) r.toInt().toString() else String.format(Locale.US, "%.1f", r)
    }
}
