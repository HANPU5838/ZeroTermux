package com.termux.zerocore.dialog

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import com.example.xh_lib.utils.UUtils
import com.termux.R
import com.termux.zerocore.utils.AppExecutors
import com.termux.zerocore.utils.PerfCpuPolicy
import com.termux.zerocore.utils.PerfGpu
import com.termux.zerocore.utils.PerfPreset
import com.termux.zerocore.utils.PerformanceTuner
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlin.math.roundToLong

class PerformanceDialog(private val host: Activity) : Dialog(host) {

    private lateinit var cpuContainer: LinearLayout
    private lateinit var temperature: TextView
    private lateinit var presetGroup: RadioGroup
    private lateinit var gpuGroup: RadioGroup

    private var cpuPolicies: List<PerfCpuPolicy> = emptyList()
    private var gpu: PerfGpu? = null
    private val targets = LinkedHashMap<String, Pair<Long, Long>>()
    private var gpuTarget: Int? = null
    private var busy = false

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val view = LayoutInflater.from(host).inflate(R.layout.dialog_performance, null)
        setContentView(view)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            attributes = attributes.apply { dimAmount = 0.6f }
        }

        cpuContainer = view.findViewById(R.id.perf_cpu_container)
        temperature = view.findViewById(R.id.perf_temperature)
        presetGroup = view.findViewById(R.id.perf_preset_group)
        gpuGroup = view.findViewById(R.id.perf_gpu_group)

        presetGroup.setOnCheckedChangeListener { _, checkedId ->
            val preset = when (checkedId) {
                R.id.perf_preset_power -> PerfPreset.Power
                R.id.perf_preset_balanced -> PerfPreset.Balanced
                R.id.perf_preset_performance -> PerfPreset.Performance
                else -> PerfPreset.Max
            }
            applyPresetToSliders(preset)
            gpu?.let { selected ->
                val level = selected.levelFor(preset)
                gpuTarget = level
                checkGpuRadio(level)
            }
        }

        view.findViewById<View>(R.id.perf_apply).setOnClickListener { apply() }
        view.findViewById<View>(R.id.perf_restore).setOnClickListener { restore() }

        load()
    }

    private fun load() {
        AppExecutors.io({
            val root = runBlocking { PerformanceTuner.hasRoot() }
            val policies = if (root) runBlocking { PerformanceTuner.readCpu() } else emptyList()
            val gpuInfo = if (root) runBlocking { PerformanceTuner.readGpu() } else null
            val temp = if (root) runBlocking { PerformanceTuner.readTemperature() } else null
            host.runOnUiThread {
                if (!isShowing) return@runOnUiThread
                if (!root) {
                    UUtils.showMsg(host.getString(R.string.perf_need_root))
                    dismiss()
                    return@runOnUiThread
                }
                cpuPolicies = policies
                gpu = gpuInfo
                bindTemperature(temp)
                bindCpu()
                bindGpu()
            }
        })
    }

    private fun bindTemperature(value: Int?) {
        temperature.text = if (value == null) {
            host.getString(R.string.perf_temperature, "-")
        } else {
            host.getString(R.string.perf_temperature, value.toString())
        }
    }

    private fun bindCpu() {
        cpuContainer.removeAllViews()
        if (cpuPolicies.isEmpty()) {
            cpuContainer.addView(label(host.getString(R.string.perf_cpu_unavailable)))
            return
        }
        cpuPolicies.forEach { policy ->
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val header = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val name = TextView(host).apply {
                text = String.format(Locale.US, host.getString(R.string.perf_cpu_cluster), policy.cpus.replace(' ', ','))
                setTextColor(Color.WHITE)
                textSize = 13f
            }
            val value = TextView(host).apply {
                setTextColor(host.getColor(R.color.md_grey_400))
                textSize = 12f
                gravity = Gravity.END
            }
            header.addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            header.addView(value, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            val bar = SeekBar(host).apply { max = 100 }
            val span = (policy.hwMaxKhz - policy.hwMinKhz).toDouble()
            val currentProgress = (((policy.maxKhz - policy.hwMinKhz) / span) * 100).toInt().coerceIn(0, 100)
            bar.progress = currentProgress
            targets[policy.id] = policy.minKhz to policy.maxKhz
            value.text = formatRange(policy.minKhz, policy.maxKhz)

            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val max = (policy.hwMinKhz + span * progress / 100.0).roundToLong()
                    val min = policy.hwMinKhz
                    targets[policy.id] = min to max
                    value.text = formatRange(min, max)
                    if (fromUser) presetGroup.clearCheck()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })

            row.addView(header)
            row.addView(bar)
            cpuContainer.addView(row)
        }
    }

    private fun bindGpu() {
        val info = gpu
        if (info == null) {
            gpuGroup.visibility = View.GONE
            return
        }
        gpuTarget = info.minLevel
        checkGpuRadio(info.minLevel)
    }

    private fun checkGpuRadio(level: Int) {
        val info = gpu ?: return
        val preset = when (level) {
            info.levelFor(PerfPreset.Power) -> R.id.perf_gpu_power
            info.levelFor(PerfPreset.Balanced) -> R.id.perf_gpu_balanced
            info.levelFor(PerfPreset.Performance) -> R.id.perf_gpu_performance
            else -> R.id.perf_gpu_max
        }
        gpuGroup.check(preset)
    }

    private fun applyPresetToSliders(preset: PerfPreset) {
        cpuPolicies.forEachIndexed { index, policy ->
            val row = cpuContainer.getChildAt(index) as? LinearLayout ?: return@forEachIndexed
            val bar = row.getChildAt(1) as? SeekBar ?: return@forEachIndexed
            bar.progress = (preset.maxFraction * 100).toInt()
            val span = (policy.hwMaxKhz - policy.hwMinKhz).toDouble()
            val min = (policy.hwMinKhz + span * preset.minFraction).roundToLong()
            val max = (policy.hwMinKhz + span * preset.maxFraction).roundToLong()
            targets[policy.id] = min to max
        }
    }

    private fun apply() {
        if (busy) return
        busy = true
        AppExecutors.io({
            runBlocking {
                if (!PerformanceTuner.hasSnapshot(host)) {
                    PerformanceTuner.saveSnapshot(host)
                }
                var ok = true
                cpuPolicies.forEach { policy ->
                    val target = targets[policy.id] ?: return@forEach
                    if (!PerformanceTuner.applyCpu(policy, target.first, target.second)) ok = false
                }
                gpuTarget?.let { if (!PerformanceTuner.applyGpu(it)) ok = false }
                ok
            }.let { ok ->
                host.runOnUiThread {
                    busy = false
                    UUtils.showMsg(host.getString(if (ok) R.string.perf_applied else R.string.perf_failed))
                    if (ok) dismiss()
                }
            }
        })
    }

    private fun restore() {
        if (busy) return
        busy = true
        AppExecutors.io({
            val ok = runBlocking { PerformanceTuner.restore(host) }
            host.runOnUiThread {
                busy = false
                UUtils.showMsg(host.getString(if (ok) R.string.perf_restored else R.string.perf_restore_failed))
                if (ok) dismiss()
            }
        })
    }

    private fun label(text: String) = TextView(host).apply {
        this.text = text
        setTextColor(host.getColor(R.color.md_grey_500))
        textSize = 12f
    }

    private fun formatRange(min: Long, max: Long): String =
        String.format(Locale.US, "%d / %d MHz", min / 1000, max / 1000)

    private fun dp(value: Int): Int =
        (value * host.resources.displayMetrics.density).toInt()
}
