package app.yosei.pad.ui

import app.yosei.pad.protocol.MacDisplayMode
import app.yosei.pad.protocol.PictureDisplay
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.json.JSONObject

/** Stable list positions, never a handset resolution or a decoded HEVC frame size. */
enum class DesktopStep {
    LARGE, LARGE_FINE, MEDIUM, MEDIUM_FINE, DEFAULT, ROOM_FINE, ROOM, SPACE_FINE, SPACE, EXTRA, MAXIMUM;

    companion object {
        val quick = listOf(LARGE, MEDIUM, DEFAULT, ROOM, SPACE)

        fun legacy(value: String, hz: Int): DesktopStep = when (value) {
            ScalePreset.LARGER_TEXT.name -> LARGE
            ScalePreset.MORE_SPACE.name -> if (hz > 60) SPACE else MAXIMUM
            else -> DEFAULT
        }
    }
}

/** An explicit per-pairing choice can equal the default and still be pinned. */
data class DesktopSizes(
    val general: DesktopStep = DesktopStep.DEFAULT,
    val hosts: Map<String, DesktopStep> = emptyMap(),
    val showAll: Boolean = false
) {
    fun read(key: String) = hosts[key] ?: general

    fun choose(key: String?, value: DesktopStep?): DesktopSizes = when {
        key == null -> if (value == null) this else copy(general = value)
        key.isBlank() -> this
        value == null -> copy(hosts = hosts - key)
        else -> copy(hosts = hosts + (key to value))
    }

    fun json(): JSONObject = JSONObject().put("general", general.name).put("all", showAll)
        .put("hosts", JSONObject().apply { hosts.forEach { (key, value) -> put(key, value.name) } })

    companion object {
        fun parse(json: JSONObject?, fallback: DesktopStep): DesktopSizes {
            if (json == null) return DesktopSizes(fallback)
            fun parseStep(value: Any?) = DesktopStep.entries.firstOrNull { it.name == value }
            val hosts = buildMap {
                val saved = json.optJSONObject("hosts") ?: return@buildMap
                for (key in saved.keys()) {
                    if (key.isBlank() || key.length > 256) continue
                    parseStep(saved.opt(key))?.let { put(key, it) }
                }
            }
            return DesktopSizes(parseStep(json.opt("general")) ?: fallback, hosts, json.optBoolean("all"))
        }
    }
}

data class DesktopOption(val step: DesktopStep, val points: PictureDisplay) {
    val highRefresh get() = MacDisplayMode.supportsHighRefresh(points.width, points.height, points.scale)
    val sizeText get() = "${points.width} × ${points.height}"
}

/**
 * One table for settings, the sidebar, hello and canvas. Keep the nine 120 Hz candidates
 * stable when changing refresh rate. Only expose the extra room above them at 60 Hz.
 * A small split window can collapse adjacent steps into a single available option.
 */
class DesktopGrid private constructor(val all: List<DesktopOption>, val hz: Int) {
    val available = all.filter { hz <= 60 || it.highRefresh }
    val quick = available.filter { it.step in DesktopStep.quick }

    fun resolve(step: DesktopStep): DesktopOption =
        available.minBy { abs(it.step.ordinal - step.ordinal) }

    fun adjacent(actual: PictureDisplay, largerText: Boolean): DesktopOption? {
        if (actual.scale != MacDisplayMode.RETINA_SCALE) return null
        val reference = available.firstOrNull { it.points.width != it.points.height }?.points
        if (reference != null && actual.width != actual.height &&
            (actual.width > actual.height) != (reference.width > reference.height)
        ) return null
        val area = actual.width.toLong() * actual.height
        return if (largerText) available.lastOrNull { it.points.width.toLong() * it.points.height < area }
        else available.firstOrNull { it.points.width.toLong() * it.points.height > area }
    }

    companion object {
        fun forWindow(width: Int, height: Int, hz: Int): DesktopGrid {
            val x = maxOf(width, height).coerceAtLeast(1)
            val y = minOf(width, height).coerceAtLeast(1)
            val from = maxOf(640.0 / x, 480.0 / y)
            val to = minOf(2560.0 / x, 1600.0 / y)
            val exact = x.toLong() * 10 == y.toLong() * 16
            fun mode(w: Int, h: Int) = if (width >= height) PictureDisplay(w, h, MacDisplayMode.RETINA_SCALE)
                else PictureDisplay(h, w, MacDisplayMode.RETINA_SCALE)
            fun legacy(preset: ScalePreset, rate: Int) =
                PadUiLogic.computeLogicalDisplaySize(x, y, preset.scale, rate)

            // Keep an even two-axis grid. When the virtual mode bounds can no longer fit
            // this aspect ratio use just the bounded default, never invent extra stretched modes.
            fun fallback(): DesktopGrid {
                val (w, h) = legacy(ScalePreset.DEFAULT, 120)
                return DesktopGrid(listOf(DesktopOption(DesktopStep.DEFAULT, mode(w, h))), hz)
            }
            if (from > to) return fallback()

            // Match both axes to one factor. Preserve measured Test30 anchors where possible.
            fun fit(factor: Double, high: Boolean, anchor: Pair<Int, Int>? = null): Pair<Int, Int>? {
                val k = factor.coerceIn(from, to)
                val a = x * k
                val b = y * k
                fun valid(w: Int, h: Int) = w in 640..2560 && h in 480..1600 &&
                    (!high || MacDisplayMode.supportsHighRefresh(w, h)) && abs(w.toDouble() * y / (x.toDouble() * h) - 1) <= .0025
                if (anchor != null && valid(anchor.first, anchor.second)) return anchor
                if (exact) {
                    val units = (a / 16).roundToInt().coerceIn(48, 160)
                    val w = units * 16
                    val h = units * 10
                    if (valid(w, h)) return w to h
                    return MacDisplayMode.fitRetina(w, h, x, y, 120)
                }
                val evenX = a.toInt() and -2
                val evenY = b.toInt() and -2
                var best: Pair<Int, Int>? = null
                var score = Double.MAX_VALUE
                for (w in evenX - 20..evenX + 20 step 2) for (h in evenY - 20..evenY + 20 step 2) {
                    if (!valid(w, h)) continue
                    val diff = hypot(w - a, h - b) + abs(w.toDouble() * y / (x.toDouble() * h) - 1) * 2000
                    if (diff < score) {
                        best = w to h
                        score = diff
                    }
                }
                return best
            }

            fun anchor(preset: ScalePreset, rate: Int): Pair<Int, Int>? {
                val raw = legacy(preset, rate)
                val base = (1.0 / preset.scale).coerceIn(from, to)
                val factor = if (rate > 60) {
                    val (w, h) = MacDisplayMode.fitRetina((x * base).roundToInt(), (y * base).roundToInt(), x, y, rate)
                    minOf(w.toDouble() / x, h.toDouble() / y)
                } else base
                return fit(factor, rate > 60, raw)
            }
            val large = anchor(ScalePreset.LARGER_TEXT, 120) ?: return fallback()
            val normal = anchor(ScalePreset.DEFAULT, 120) ?: return fallback()
            val space = anchor(ScalePreset.MORE_SPACE, 120) ?: return fallback()
            val max = anchor(ScalePreset.MORE_SPACE, 60) ?: space
            val rows = mutableListOf<DesktopOption>()
            fun add(step: DesktopStep, pair: Pair<Int, Int>?) {
                if (pair == null) return
                val point = mode(pair.first, pair.second)
                // At a pixel limit two independently rounded modes can be out of order by 2 pt.
                // Preserve the earlier anchor (especially Default), never let that happen in the list.
                fun before(a: PictureDisplay, b: PictureDisplay) =
                    a.width <= b.width && a.height <= b.height && a != b
                if (rows.any { row -> if (step < row.step) !before(point, row.points) else !before(row.points, point) }) return
                rows.add(DesktopOption(step, point))
            }
            // Register anchors first so a duplicate can never hide Default or a quick step.
            add(DesktopStep.DEFAULT, normal)
            add(DesktopStep.LARGE, large)
            add(DesktopStep.SPACE, space)
            for (i in listOf(2, 6, 1, 3, 5, 7)) {
                val (left, right) = if (i < 4) large to normal else normal to space
                val wide = left.first + (right.first - left.first) * (i % 4) / 4.0
                if (wide <= left.first || wide >= right.first) continue
                val candidate = fit(wide / x, true) ?: continue
                if (candidate.first in left.first..right.first) add(DesktopStep.entries[i], candidate)
            }
            if (max.first > space.first) {
                val mid = (max.first + space.first) / 2.0
                val middle = fit((if (exact) ceil(mid / 16) * 16 else mid) / x, false)
                if (middle != null && middle.first in (space.first + 1) until max.first)
                    add(DesktopStep.EXTRA, middle)
                add(DesktopStep.MAXIMUM, max)
            }
            return DesktopGrid(rows.sortedBy { it.step }, hz)
        }
    }
}
