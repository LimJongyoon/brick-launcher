package com.brick.launcher

import android.graphics.Color

/**
 * A colour scheme: one flat background, one text colour, one dim colour. "Inverted" blocks
 * (selection, menu tab, LCD number boxes) are simply fg on bg swapped.
 */
data class Skin(
    val id: String,
    val label: String,
    val bg: Int,
    val fg: Int,
    val dim: Int,
    /** Sharp-dictionary style inverted number boxes in front of home apps. */
    val numbered: Boolean,
    /** Phosphor glow + scanlines (CRT look). */
    val crt: Boolean,
) {
    companion object {
        val ALL = listOf(
            Skin("lcd", "LCD 다크", Color.parseColor("#12150F"), Color.parseColor("#A9B79A"),
                Color.parseColor("#4C5544"), numbered = true, crt = false),
            Skin("matrix", "매트릭스", Color.parseColor("#000000"), Color.parseColor("#33FF66"),
                Color.parseColor("#146B2C"), numbered = false, crt = true),
            Skin("amber", "앰버 CRT", Color.parseColor("#0A0700"), Color.parseColor("#FFB000"),
                Color.parseColor("#6B4A00"), numbered = false, crt = true),
        )

        fun byId(id: String?) = ALL.firstOrNull { it.id == id } ?: ALL[0]
    }
}
