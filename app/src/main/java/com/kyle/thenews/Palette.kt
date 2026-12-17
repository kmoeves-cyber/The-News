package com.kyle.thenews

/** Neon colors shared by the widget and the app, as ARGB longs. */
object Palette {
    const val SPACE = 0xFF070B16        // app background
    const val PANEL = 0xFF0E1428        // app surfaces
    const val PANEL_RAISED = 0xFF141C36
    const val TEXT = 0xFFF1F5F9
    const val TEXT_DIM = 0xFFA3B1C6
    const val TEXT_FAINT = 0xFF64748B
    const val CYAN = 0xFF22D3EE
    const val MAGENTA = 0xFFE879F9
    const val VIOLET = 0xFFA78BFA
    const val METER_OFF = 0x26FFFFFFL

    private val TAGS = mapOf(
        "Phones" to CYAN,
        "Apps" to 0xFF38BDF8,
        "Search" to 0xFF60A5FA,
        "Work" to 0xFFA3E635,
        "Money" to 0xFFFBBF24,
        "Privacy" to MAGENTA,
        "Safety" to 0xFFFB923C,
        "Health" to 0xFFFB7185,
        "School" to 0xFF34D399,
        "Home" to 0xFF2DD4BF,
        "Cars" to 0xFFF472B6,
        "Creative" to 0xFFC084FC,
        "Rules" to 0xFFFACC15,
        "Research" to VIOLET,
    )

    /** Each topic gets its own neon accent. */
    fun forTag(tag: String): Long = TAGS[tag] ?: VIOLET
}
