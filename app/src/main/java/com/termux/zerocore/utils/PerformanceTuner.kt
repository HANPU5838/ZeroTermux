package com.termux.zerocore.utils

import android.content.Context
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class PerfCpuPolicy(
    val id: String,
    val cpus: String,
    val minKhz: Long,
    val maxKhz: Long,
    val hwMinKhz: Long,
    val hwMaxKhz: Long,
)

data class PerfGpu(
    val levels: Int,
    val minLevel: Int,
    val maxLevel: Int,
    val freqsKhz: List<Long>,
) {
    fun levelFor(preset: PerfPreset): Int =
        when (preset) {
            PerfPreset.Power -> levels - 1
            PerfPreset.Balanced -> (levels - 1) / 2
            PerfPreset.Performance -> (levels - 1) / 4
            PerfPreset.Max -> 0
        }.coerceIn(0, levels - 1)

    fun khzFor(level: Int): Long = freqsKhz.getOrElse(level) { 0L }
}

enum class PerfPreset(val minFraction: Double, val maxFraction: Double) {
    Power(0.0, 0.0),
    Balanced(0.0, 0.5),
    Performance(0.4, 1.0),
    Max(1.0, 1.0),
}

object PerformanceTuner {

    private const val PREFS = "zt_performance"
    private const val KEY_SNAPSHOT = "snapshot"
    private const val CPU_ROOT = "/sys/devices/system/cpu/cpufreq"
    private const val KGSL_ROOT = "/sys/class/kgsl/kgsl-3d0"

    suspend fun hasRoot(): Boolean = withContext(Dispatchers.IO) {
        runCatching { Shell.cmd("id").exec().isSuccess }.getOrDefault(false)
    }

    suspend fun readCpu(): List<PerfCpuPolicy> = withContext(Dispatchers.IO) {
        val script = "for p in $CPU_ROOT/policy*; do [ -d \"\$p\" ] || continue; " +
            "echo \"\${p##*/}|\$(cat \$p/related_cpus 2>/dev/null)|\$(cat \$p/scaling_min_freq 2>/dev/null)|" +
            "\$(cat \$p/scaling_max_freq 2>/dev/null)|\$(cat \$p/cpuinfo_min_freq 2>/dev/null)|" +
            "\$(cat \$p/cpuinfo_max_freq 2>/dev/null)\"; done"
        Shell.cmd(script).exec().out.mapNotNull { line ->
            val parts = line.trim().split('|')
            if (parts.size < 6) return@mapNotNull null
            val min = parts[2].toLongOrNull() ?: return@mapNotNull null
            val max = parts[3].toLongOrNull() ?: return@mapNotNull null
            val hwMin = parts[4].toLongOrNull() ?: min
            val hwMax = parts[5].toLongOrNull() ?: max
            PerfCpuPolicy(
                id = parts[0],
                cpus = parts[1].trim(),
                minKhz = min,
                maxKhz = max,
                hwMinKhz = hwMin.coerceAtLeast(1),
                hwMaxKhz = hwMax.coerceAtLeast(hwMin + 1),
            )
        }.sortedBy { it.id.removePrefix("policy").toIntOrNull() ?: 0 }
    }

    suspend fun readGpu(): PerfGpu? = withContext(Dispatchers.IO) {
        val script = "G=$KGSL_ROOT; [ -d \"\$G\" ] || { echo none; exit 0; }; " +
            "echo \"\$(cat \$G/num_pwrlevels 2>/dev/null)|\$(cat \$G/min_pwrlevel 2>/dev/null)|" +
            "\$(cat \$G/max_pwrlevel 2>/dev/null)|\$(cat \$G/gpu_available_frequencies 2>/dev/null)\""
        val line = Shell.cmd(script).exec().out.firstOrNull()?.trim() ?: return@withContext null
        if (line == "none") return@withContext null
        val parts = line.split('|')
        if (parts.size < 4) return@withContext null
        val levels = parts[0].toIntOrNull() ?: return@withContext null
        val freqs = parts[3].split(' ').mapNotNull { it.trim().toLongOrNull() }
        if (levels <= 0 || freqs.isEmpty()) return@withContext null
        PerfGpu(
            levels = levels,
            minLevel = (parts[1].toIntOrNull() ?: 0).coerceIn(0, levels - 1),
            maxLevel = (parts[2].toIntOrNull() ?: 0).coerceIn(0, levels - 1),
            freqsKhz = freqs,
        )
    }

    suspend fun readTemperature(): Int? = withContext(Dispatchers.IO) {
        val script = "for z in /sys/class/thermal/thermal_zone*/temp; do cat \"\$z\" 2>/dev/null; done | sort -n | tail -1"
        val raw = Shell.cmd(script).exec().out.firstOrNull()?.trim()?.toLongOrNull() ?: return@withContext null
        (raw / 1000L).toInt()
    }

    suspend fun saveSnapshot(context: Context) = withContext(Dispatchers.IO) {
        val cpu = readCpu()
        val gpu = readGpu()
        val cpuArray = JSONArray()
        cpu.forEach {
            cpuArray.put(
                JSONObject()
                    .put("id", it.id)
                    .put("min", it.minKhz)
                    .put("max", it.maxKhz)
            )
        }
        val root = JSONObject().put("cpu", cpuArray)
        gpu?.let {
            root.put("gpuMin", it.minLevel).put("gpuMax", it.maxLevel)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SNAPSHOT, root.toString()).apply()
        cpu to gpu
    }

    suspend fun applyCpu(policy: PerfCpuPolicy, minKhz: Long, maxKhz: Long): Boolean =
        withContext(Dispatchers.IO) {
            val min = minKhz.coerceIn(policy.hwMinKhz, policy.hwMaxKhz)
            val max = maxKhz.coerceIn(min, policy.hwMaxKhz)
            val script = "P=$CPU_ROOT/${policy.id}; [ -d \"\$P\" ] || exit 2; " +
                "if [ $min -gt \$(cat \$P/scaling_max_freq) ]; then echo $max > \$P/scaling_max_freq || exit 3; fi; " +
                "echo $min > \$P/scaling_min_freq || exit 4; " +
                "echo $max > \$P/scaling_max_freq || exit 5"
            Shell.cmd(script).exec().isSuccess
        }

    suspend fun applyGpu(level: Int): Boolean = withContext(Dispatchers.IO) {
        val script = "G=$KGSL_ROOT; [ -d \"\$G\" ] || exit 2; " +
            "M=\$(cat \$G/max_pwrlevel 2>/dev/null); " +
            "if [ -n \"\$M\" ] && [ $level -lt \$M ]; then echo $level > \$G/max_pwrlevel || exit 3; fi; " +
            "echo $level > \$G/min_pwrlevel || exit 4; " +
            "echo $level > \$G/max_pwrlevel || exit 5"
        Shell.cmd(script).exec().isSuccess
    }

    suspend fun restore(context: Context): Boolean = withContext(Dispatchers.IO) {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SNAPSHOT, null) ?: return@withContext false
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@withContext false
        val cpu = root.optJSONArray("cpu") ?: JSONArray()
        var ok = true
        for (i in 0 until cpu.length()) {
            val item = cpu.getJSONObject(i)
            val id = item.optString("id")
            val min = item.optLong("min")
            val max = item.optLong("max")
            val script = "P=$CPU_ROOT/$id; [ -d \"\$P\" ] || exit 0; " +
                "echo $max > \$P/scaling_max_freq 2>/dev/null; " +
                "echo $min > \$P/scaling_min_freq 2>/dev/null; " +
                "echo $max > \$P/scaling_max_freq 2>/dev/null"
            if (!Shell.cmd(script).exec().isSuccess) ok = false
        }
        if (root.has("gpuMin")) {
            val gMin = root.optInt("gpuMin")
            val gMax = root.optInt("gpuMax")
            val script = "G=$KGSL_ROOT; [ -d \"\$G\" ] || exit 0; " +
                "echo $gMax > \$G/max_pwrlevel 2>/dev/null; " +
                "echo $gMin > \$G/min_pwrlevel 2>/dev/null; " +
                "echo $gMax > \$G/max_pwrlevel 2>/dev/null"
            if (!Shell.cmd(script).exec().isSuccess) ok = false
        }
        if (ok) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_SNAPSHOT).apply()
        }
        ok
    }

    fun hasSnapshot(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SNAPSHOT, null) != null
}
