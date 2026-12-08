package com.ftms.treadmillpacer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class WorkoutRepository(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        "com.ftms.treadmillpacer.workouts_v1",
        Context.MODE_PRIVATE
    )

    companion object {
        private const val KEY_CUSTOM_WORKOUTS = "custom_workouts_json"
        private const val KEY_BUILTIN_OVERRIDES = "builtin_overrides_json"
        private const val KEY_SELECTED_ID = "selected_workout_id"
        private const val KEY_SETTINGS = "app_settings_json"
    }

    fun getAllWorkouts(): List<WorkoutPreset> {
        val overrides = loadBuiltinOverrides()
        val builtIns = WorkoutCatalog.DEFAULT_PRESETS.map { base ->
            val ov = overrides[base.id]
            if (ov != null) {
                base.copy(
                    day = ov.day,
                    name = ov.name,
                    note = WorkoutCatalog.buildAutoNote(ov.steps),
                    steps = ov.steps,
                    isBuiltIn = true,
                    isModifiedBuiltIn = true
                )
            } else {
                base
            }
        }
        val customs = loadCustomWorkouts()
        return customs + builtIns
    }

    fun getSelectedWorkoutId(): String? = prefs.getString(KEY_SELECTED_ID, null)

    fun setSelectedWorkoutId(id: String) {
        prefs.edit().putString(KEY_SELECTED_ID, id).apply()
    }

    fun saveWorkout(preset: WorkoutPreset) {
        val cleanSteps = preset.steps.ifEmpty {
            listOf(WorkoutStep("Walk", "walk", 60, 6.0, 1.0))
        }
        val cleanName = preset.name.trim().ifEmpty { "Custom Workout" }
        val cleanDay = preset.day.trim().ifEmpty { "CUSTOM" }
        val normalized = preset.copy(
            name = cleanName,
            day = cleanDay,
            note = WorkoutCatalog.buildAutoNote(cleanSteps),
            steps = cleanSteps
        )

        val isDefaultId = WorkoutCatalog.DEFAULT_PRESETS.any { it.id == normalized.id }
        if (isDefaultId) {
            val map = loadBuiltinOverrides().toMutableMap()
            map[normalized.id] = normalized.copy(isBuiltIn = true, isModifiedBuiltIn = true)
            persistBuiltinOverrides(map)
        } else {
            val list = loadCustomWorkouts().toMutableList()
            val idx = list.indexOfFirst { it.id == normalized.id }
            val toSave = normalized.copy(isBuiltIn = false, isModifiedBuiltIn = false)
            if (idx >= 0) {
                list[idx] = toSave
            } else {
                list.add(0, toSave)
            }
            persistCustomWorkouts(list)
        }
    }

    fun deleteCustomWorkout(id: String) {
        val list = loadCustomWorkouts().filterNot { it.id == id }
        persistCustomWorkouts(list)
    }

    fun resetBuiltInPreset(id: String) {
        val map = loadBuiltinOverrides().toMutableMap()
        if (map.remove(id) != null) {
            persistBuiltinOverrides(map)
        }
    }

    fun getSettings(): AppSettings {
        val raw = prefs.getString(KEY_SETTINGS, null) ?: return AppSettings()
        return try {
            val obj = JSONObject(raw)
            AppSettings(
                maxSpeedCap = obj.optDouble("maxSpeedCap", 18.0).coerceIn(4.0, WorkoutCatalog.HARD_MAX_SPEED),
                maxInclineCap = obj.optDouble("maxInclineCap", 15.0).coerceIn(0.0, WorkoutCatalog.HARD_MAX_INCLINE),
                warnLeadSec = obj.optInt("warnLeadSec", 5).coerceIn(3, 20),
                keepManualOffsetAcrossSteps = obj.optBoolean("keepManualOffsetAcrossSteps", false)
            )
        } catch (_: Exception) {
            AppSettings()
        }
    }

    fun saveSettings(s: AppSettings) {
        val obj = JSONObject().apply {
            put("maxSpeedCap", s.maxSpeedCap)
            put("maxInclineCap", s.maxInclineCap)
            put("warnLeadSec", s.warnLeadSec)
            put("keepManualOffsetAcrossSteps", s.keepManualOffsetAcrossSteps)
        }
        prefs.edit().putString(KEY_SETTINGS, obj.toString()).apply()
    }

    private fun loadCustomWorkouts(): List<WorkoutPreset> {
        val raw = prefs.getString(KEY_CUSTOM_WORKOUTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<WorkoutPreset>()
            for (i in 0 until arr.length()) {
                val p = parsePresetJson(arr.getJSONObject(i), isBuiltIn = false, isModified = false)
                if (p != null) result.add(p)
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persistCustomWorkouts(list: List<WorkoutPreset>) {
        val arr = JSONArray()
        for (p in list) arr.put(serializePresetJson(p))
        prefs.edit().putString(KEY_CUSTOM_WORKOUTS, arr.toString()).apply()
    }

    private fun loadBuiltinOverrides(): Map<String, WorkoutPreset> {
        val raw = prefs.getString(KEY_BUILTIN_OVERRIDES, null) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val map = mutableMapOf<String, WorkoutPreset>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val p = parsePresetJson(obj.getJSONObject(k), isBuiltIn = true, isModified = true)
                if (p != null) map[k] = p
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun persistBuiltinOverrides(map: Map<String, WorkoutPreset>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, serializePresetJson(v))
        prefs.edit().putString(KEY_BUILTIN_OVERRIDES, obj.toString()).apply()
    }

    private fun serializePresetJson(p: WorkoutPreset): JSONObject {
        val stepsArr = JSONArray()
        for (s in p.steps) {
            stepsArr.put(JSONObject().apply {
                put("name", s.name)
                put("type", s.type)
                put("durationSec", s.durationSec)
                put("speedKmh", s.speedKmh)
                put("inclinePct", s.inclinePct)
            })
        }
        return JSONObject().apply {
            put("id", p.id)
            put("day", p.day)
            put("name", p.name)
            put("steps", stepsArr)
        }
    }

    private fun parsePresetJson(obj: JSONObject, isBuiltIn: Boolean, isModified: Boolean): WorkoutPreset? {
        val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
        val name = obj.optString("name").takeIf { it.isNotBlank() } ?: "Workout"
        val day = obj.optString("day").takeIf { it.isNotBlank() } ?: "CUSTOM"
        val stepsArr = obj.optJSONArray("steps") ?: return null
        val steps = mutableListOf<WorkoutStep>()
        for (i in 0 until stepsArr.length()) {
            val so = stepsArr.getJSONObject(i)
            val sName = so.optString("name").ifBlank { "Step ${i + 1}" }
            val dur = so.optInt("durationSec", 60).coerceIn(5, 7200)
            val spd = so.optDouble("speedKmh", 6.0).coerceIn(WorkoutCatalog.HARD_MIN_SPEED, WorkoutCatalog.HARD_MAX_SPEED)
            val inc = so.optDouble("inclinePct", 0.0).coerceIn(WorkoutCatalog.HARD_MIN_INCLINE, WorkoutCatalog.HARD_MAX_INCLINE)
            val type = so.optString("type").ifBlank { WorkoutCatalog.inferStepType(sName, spd, inc) }
            steps.add(WorkoutStep(sName, type, dur, spd, inc))
        }
        if (steps.isEmpty()) return null
        return WorkoutPreset(
            id = id,
            day = day,
            name = name,
            note = WorkoutCatalog.buildAutoNote(steps),
            steps = steps,
            isBuiltIn = isBuiltIn,
            isModifiedBuiltIn = isModified
        )
    }
}
