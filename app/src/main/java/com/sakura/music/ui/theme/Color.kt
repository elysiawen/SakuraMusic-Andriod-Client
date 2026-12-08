package com.sakura.music.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * 中性色，对齐桌面端 `themes.css`。
 *
 * 数值直接取自桌面端那两条规则：
 *
 * - 浅色 `:root { --bg / --bg-soft / --surface / --border / --text ... }`
 * - 深色 `:root[data-theme='dark'] { ... }`（它引用 `--dark-*` 那批变量）
 *
 * 为什么不用 Material 自动生成的色调：自动生成的中性色带一点紫调，
 * 铺在只有中性色的界面上会显脏；桌面端这批是手挑的冷灰，两边保持一致
 * 才能让「经典」播放页和主界面对得上。
 */
object Neutral {
    // ---- 浅色（桌面端 `:root`） ----
    /** `--bg: #ffffff` */
    val BackgroundLight = Color(0xFFFFFFFF)
    /** `--bg-soft: #f7f8fb` */
    val BackgroundSoftLight = Color(0xFFF7F8FB)
    /** `--bg-elevated: #ffffff` */
    val SurfaceLight = Color(0xFFFFFFFF)
    /** `--surface: rgba(247, 248, 251, 0.9)` → 压到不透明的等价色 */
    val SurfaceContainerLight = Color(0xFFF7F8FB)
    val SurfaceContainerLowLight = Color(0xFFF7F8FB)
    val SurfaceContainerLowestLight = Color(0xFFFFFFFF)
    /** `--surface-hover: rgba(15, 23, 42, 0.045)` 叠在白底上 */
    val SurfaceVariantLight = Color(0xFFF3F4F7)
    val SurfaceContainerHighestLight = Color(0xFFEDEEF2)
    /** `--border: rgba(15, 23, 42, 0.08)` 叠在白底上 */
    val OutlineLight = Color(0xFFE4E6EA)
    /** `--border-strong: rgba(15, 23, 42, 0.14)` 叠在白底上 */
    val OutlineVariantLight = Color(0xFFD9DCE2)
    /** `--text: #141a26` */
    val OnBackgroundLight = Color(0xFF141A26)
    /** `--text-muted: #5b6579` */
    val OnSurfaceVariantLight = Color(0xFF5B6579)
    /** `--text-faint: #8a93a6` */
    val TextFaintLight = Color(0xFF8A93A6)
    /** `--danger: #d93a44` */
    val ErrorLight = Color(0xFFD93A44)
    val OnErrorLight = Color(0xFFFFFFFF)
    val ErrorContainerLight = Color(0xFFFBE3E4)
    /** `--success: #168a63` */
    val SuccessLight = Color(0xFF168A63)

    // ---- 深色（桌面端 `--dark-*`） ----
    /** `--dark-bg: #080b14` */
    val BackgroundDark = Color(0xFF080B14)
    /** `--dark-bg-soft: #0b1020` */
    val BackgroundSoftDark = Color(0xFF0B1020)
    /** `--dark-bg-elevated: #101627` */
    val SurfaceDark = Color(0xFF101627)
    /** `--dark-surface: rgba(18, 24, 42, 0.72)` → 压到不透明的等价色 */
    val SurfaceContainerDark = Color(0xFF12182A)
    val SurfaceContainerLowDark = Color(0xFF101627)
    val SurfaceContainerLowestDark = Color(0xFF080B14)
    /** `--dark-surface-hover: rgba(255,255,255,0.055)` 叠在深底上 */
    val SurfaceVariantDark = Color(0xFF1A2032)
    val SurfaceContainerHighestDark = Color(0xFF1E2538)
    /** `--dark-border: rgba(255, 255, 255, 0.075)` 叠在深底上 */
    val OutlineDark = Color(0xFF1B2133)
    /** `--dark-border-strong: rgba(255, 255, 255, 0.14)` 叠在深底上 */
    val OutlineVariantDark = Color(0xFF272E42)
    /** `--dark-text: #eef2fb` */
    val OnBackgroundDark = Color(0xFFEEF2FB)
    /** `--dark-text-muted: #9aa5bc` */
    val OnSurfaceVariantDark = Color(0xFF9AA5BC)
    /** `--dark-text-faint: #68748c` */
    val TextFaintDark = Color(0xFF68748C)
    /** `--dark-danger: #ff6b81` */
    val ErrorDark = Color(0xFFFF6B81)
    val OnErrorDark = Color(0xFF3D0A12)
    val ErrorContainerDark = Color(0xFF5C121E)
    /** `--dark-success: #4fd1a1` */
    val SuccessDark = Color(0xFF4FD1A1)
}

/**
 * 可选的强调色板，**和桌面端 `PALETTES` 一一对应**。
 *
 * 桌面端 `stores/theme.ts:24-30` 的五套：
 *
 * ```ts
 * { id: 'deep',     name: '深海', accent: '#5b8cff', accent2: '#8fb6ff' }
 * { id: 'sakura',   name: '樱花', accent: '#ff7aa2', accent2: '#ffb3c7' }
 * { id: 'matcha',   name: '抹茶', accent: '#6fc47a', accent2: '#b7e4a8' }
 * { id: 'wisteria', name: '紫藤', accent: '#a78bfa', accent2: '#c4b5fd' }
 * { id: 'sunset',   name: '晚霞', accent: '#ff9a62', accent2: '#ffc48a' }
 * ```
 *
 * 顺序也照抄——桌面端面板第一格就是默认的「深海」，用户不用先找。
 *
 * 原来安卓端有 8 套（靛青 / 海蓝 / 青碧 / 苔绿 / 琥珀 / 樱粉 / 紫藤 / 石墨），
 * 那批是早期按 Material 色轮挑的，和桌面端对不上：同一个「紫藤」两边颜色
 * 不一样，用户在两台设备上看到的是两套观感。现在统一成桌面端这 5 套。
 *
 * `id` 用桌面端的字符串（而不是枚举名），这样存档能互通、也方便对照。
 */
enum class AccentTheme(val id: String, val label: String) {
    /** `deep` — 默认。 */
    Deep("deep", "深海"),
    Sakura("sakura", "樱花"),
    Matcha("matcha", "抹茶"),
    Wisteria("wisteria", "紫藤"),
    Sunset("sunset", "晚霞"),

    /**
     * 自定义配色（桌面端 `palette === 'custom'`）。
     *
     * 颜色不在枚举里，存在 [CustomAccent] 里——和桌面端把它放
     * `customAccent` / `customAccent2` 而不是 `PALETTES` 表里是同一个理由：
     * 预设是写死的常量，自定义是用户选的运行时值。
     */
    Custom("custom", "自定义");

    companion object {
        /** 没存过、或存了不认识的值时回落到深海：桌面端的 `DEFAULT_PALETTE`。 */
        val Default = Deep

        /** 面板里按顺序展示的项：五套预设 + 自定义。 */
        val picker: List<AccentTheme> = listOf(Deep, Sakura, Matcha, Wisteria, Sunset, Custom)

        /**
         * 按 id 查。
         *
         * 兼容两种写法：桌面端的 `deep` 这种小写 id，以及老存档里
         * `Indigo` / `Sakura` 这种枚举名（`fromId` 之前用的是 `name`）。
         * 老名字里只有 `Sakura` / `Wisteria` 能对上，其余回落到默认——
         * 反正那几套颜色本来也不在桌面端的表里。
         */
        fun fromId(id: String?): AccentTheme =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
                ?: entries.firstOrNull { it.name.equals(id, ignoreCase = true) }
                ?: Default
    }
}

/**
 * 自定义配色的两个色值。
 *
 * 对齐桌面端 `DEFAULT_CUSTOM_ACCENT` / `DEFAULT_CUSTOM_ACCENT2`
 * （`stores/theme.ts:41-42`）：没选过时就是深海那一对，这样用户第一次点进
 * 「自定义」看到的是个合理的起点，而不是一片黑。
 */
object CustomAccent {
    val DefaultPrimary = Color(0xFF5B8CFF)
    val DefaultSecondary = Color(0xFF8FB6FF)

    /**
     * 挑一个铺在 [accent] 色块上的文字色。
     *
     * 桌面端 `contrastOn()`（`stores/theme.ts:83-90`）：按 sRGB 相对亮度算，
     * 亮底配深字、暗底配白字。预设那几套是手挑的 `--accent-contrast`，
     * 自定义没法手挑，只能算。
     */
    fun contrastOn(accent: Color): Color {
        val luminance = 0.2126f * accent.red + 0.7152f * accent.green + 0.0722f * accent.blue
        return if (luminance > 0.6f) Color(0xFF10151F) else Color(0xFFFFFFFF)
    }
}

/** 一个强调色需要定义的那几个角色。 */
data class AccentColors(
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val secondary: Color,
    val onSecondary: Color,
    val secondaryContainer: Color,
    val onSecondaryContainer: Color,
    val tertiary: Color,
    val onTertiary: Color,
)

/**
 * 浅色下的强调色。
 *
 * `primary` 直接取桌面端的 `--accent`，`secondary` 取 `--accent-2`——
 * 播放页那条胶囊播放键的渐变就是 `linear-gradient(accent, accent-2)`
 * （`TransportBar.vue:251`），两边必须同源，否则渐变对不上。
 *
 * `onPrimary` 取桌面端的 `--accent-contrast`（`themes.css:10/16/22/28/34`）：
 * 深海是白字，其余四套是深色字——那是手挑的，按亮度算反而不准。
 *
 * container 那几档桌面端没有直接对应值，用 accent 掺中性底得到：
 * 浅色下 `primaryContainer` = accent 12% 铺在白底上，
 * `onPrimaryContainer` = accent 压深到能当正文。
 *
 * @param customPrimary 自定义配色时用的主色（[AccentTheme.Custom] 才读）。
 * @param customSecondary 自定义配色时用的次色。
 */
fun lightAccent(
    theme: AccentTheme,
    customPrimary: Color = CustomAccent.DefaultPrimary,
    customSecondary: Color = CustomAccent.DefaultSecondary,
): AccentColors = when (theme) {
    AccentTheme.Deep -> AccentColors(
        primary = Color(0xFF5B8CFF),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFE3ECFF),
        onPrimaryContainer = Color(0xFF12275C),
        secondary = Color(0xFF8FB6FF),
        onSecondary = Color(0xFF102A5C),
        secondaryContainer = Color(0xFFEAF1FF),
        onSecondaryContainer = Color(0xFF16294F),
        tertiary = Color(0xFF7C8CFF),
        onTertiary = Color(0xFFFFFFFF),
    )

    AccentTheme.Sakura -> AccentColors(
        primary = Color(0xFFFF7AA2),
        onPrimary = Color(0xFF3D0C1B),
        primaryContainer = Color(0xFFFFE6EC),
        onPrimaryContainer = Color(0xFF5C1229),
        secondary = Color(0xFFFFB3C7),
        onSecondary = Color(0xFF4A1224),
        secondaryContainer = Color(0xFFFFEDF1),
        onSecondaryContainer = Color(0xFF5C1A2C),
        tertiary = Color(0xFFFF9EB8),
        onTertiary = Color(0xFF3D0C1B),
    )

    AccentTheme.Matcha -> AccentColors(
        primary = Color(0xFF6FC47A),
        onPrimary = Color(0xFF0E2A12),
        primaryContainer = Color(0xFFE3F7E3),
        onPrimaryContainer = Color(0xFF14361A),
        secondary = Color(0xFFB7E4A8),
        onSecondary = Color(0xFF17331A),
        secondaryContainer = Color(0xFFEDF8E9),
        onSecondaryContainer = Color(0xFF1B3A1F),
        tertiary = Color(0xFF8FD08F),
        onTertiary = Color(0xFF0E2A12),
    )

    AccentTheme.Wisteria -> AccentColors(
        primary = Color(0xFFA78BFA),
        onPrimary = Color(0xFF1C1235),
        primaryContainer = Color(0xFFEDE6FF),
        onPrimaryContainer = Color(0xFF2C1E52),
        secondary = Color(0xFFC4B5FD),
        onSecondary = Color(0xFF241845),
        secondaryContainer = Color(0xFFF1EBFF),
        onSecondaryContainer = Color(0xFF31235C),
        tertiary = Color(0xFFB9A2FF),
        onTertiary = Color(0xFF1C1235),
    )

    AccentTheme.Sunset -> AccentColors(
        primary = Color(0xFFFF9A62),
        onPrimary = Color(0xFF3A1608),
        primaryContainer = Color(0xFFFFE9DC),
        onPrimaryContainer = Color(0xFF4F1F0C),
        secondary = Color(0xFFFFC48A),
        onSecondary = Color(0xFF42200C),
        secondaryContainer = Color(0xFFFFF1E4),
        onSecondaryContainer = Color(0xFF532711),
        tertiary = Color(0xFFFFB07C),
        onTertiary = Color(0xFF3A1608),
    )

    /*
     * 自定义：主色次色由用户选，其余角色按它算。
     *
     * 对齐桌面端 `apply()`（`stores/theme.ts:146-150`）：只覆盖
     * `--accent` / `--accent-2` / `--accent-contrast` 三个变量，别的角色
     * 跟着 CSS 里的 `color-mix()` 自动派生。安卓没有 `color-mix`，
     * 这里用 `copy(alpha=)` 叠出同样的效果。
     */
    AccentTheme.Custom -> AccentColors(
        primary = customPrimary,
        onPrimary = CustomAccent.contrastOn(customPrimary),
        primaryContainer = customPrimary.copy(alpha = 0.14f),
        onPrimaryContainer = customPrimary,
        secondary = customSecondary,
        onSecondary = CustomAccent.contrastOn(customSecondary),
        secondaryContainer = customSecondary.copy(alpha = 0.14f),
        onSecondaryContainer = customSecondary,
        tertiary = customSecondary,
        onTertiary = CustomAccent.contrastOn(customSecondary),
    )
}

/**
 * 深色下的强调色。
 *
 * 桌面端深色模式**不换 accent**（`themes.css:141-165` 只改中性色，
 * `--accent` 仍是 `data-palette` 那一条规则给的值）。所以这里 `primary`
 * 用的还是同一个十六进制色。
 *
 * 唯一要调的是 `onPrimary`：桌面端 `--accent-contrast` 是为浅色底挑的
 * （深海配白字、其余配深字），铺在深色页面上同样成立——它本来就是
 * 「铺在 accent 色块上的字」，和页面底色无关，所以照抄。
 *
 * container 那几档在深色下要压暗，否则一大块浅色会刺眼。
 *
 * @param customPrimary 自定义配色时用的主色（[AccentTheme.Custom] 才读）。
 * @param customSecondary 自定义配色时用的次色。
 */
fun darkAccent(
    theme: AccentTheme,
    customPrimary: Color = CustomAccent.DefaultPrimary,
    customSecondary: Color = CustomAccent.DefaultSecondary,
): AccentColors = when (theme) {
    AccentTheme.Deep -> AccentColors(
        primary = Color(0xFF5B8CFF),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFF22386E),
        onPrimaryContainer = Color(0xFFD8E3FF),
        secondary = Color(0xFF8FB6FF),
        onSecondary = Color(0xFF0B1E45),
        secondaryContainer = Color(0xFF1B2C55),
        onSecondaryContainer = Color(0xFFDDE8FF),
        tertiary = Color(0xFF7C8CFF),
        onTertiary = Color(0xFF0B1240),
    )

    AccentTheme.Sakura -> AccentColors(
        primary = Color(0xFFFF7AA2),
        onPrimary = Color(0xFF3D0C1B),
        primaryContainer = Color(0xFF6B1F35),
        onPrimaryContainer = Color(0xFFFFDDE6),
        secondary = Color(0xFFFFB3C7),
        onSecondary = Color(0xFF421326),
        secondaryContainer = Color(0xFF5C2032),
        onSecondaryContainer = Color(0xFFFFE3EA),
        tertiary = Color(0xFFFF9EB8),
        onTertiary = Color(0xFF3D0C1B),
    )

    AccentTheme.Matcha -> AccentColors(
        primary = Color(0xFF6FC47A),
        onPrimary = Color(0xFF0E2A12),
        primaryContainer = Color(0xFF1F4A26),
        onPrimaryContainer = Color(0xFFDDF6DC),
        secondary = Color(0xFFB7E4A8),
        onSecondary = Color(0xFF17331A),
        secondaryContainer = Color(0xFF25412A),
        onSecondaryContainer = Color(0xFFE7F8E1),
        tertiary = Color(0xFF8FD08F),
        onTertiary = Color(0xFF0E2A12),
    )

    AccentTheme.Wisteria -> AccentColors(
        primary = Color(0xFFA78BFA),
        onPrimary = Color(0xFF1C1235),
        primaryContainer = Color(0xFF3E2C70),
        onPrimaryContainer = Color(0xFFE9E1FF),
        secondary = Color(0xFFC4B5FD),
        onSecondary = Color(0xFF241845),
        secondaryContainer = Color(0xFF352858),
        onSecondaryContainer = Color(0xFFEFE8FF),
        tertiary = Color(0xFFB9A2FF),
        onTertiary = Color(0xFF1C1235),
    )

    AccentTheme.Sunset -> AccentColors(
        primary = Color(0xFFFF9A62),
        onPrimary = Color(0xFF3A1608),
        primaryContainer = Color(0xFF6A2E12),
        onPrimaryContainer = Color(0xFFFFE4D2),
        secondary = Color(0xFFFFC48A),
        onSecondary = Color(0xFF42200C),
        secondaryContainer = Color(0xFF5A2C14),
        onSecondaryContainer = Color(0xFFFFEDDD),
        tertiary = Color(0xFFFFB07C),
        onTertiary = Color(0xFF3A1608),
    )

    /*
     * 自定义在深色下同样不换色——桌面端深色模式也不动 `--accent`。
     * 只有 container 那几档要压暗，否则一大块浅色会刺眼。
     */
    AccentTheme.Custom -> AccentColors(
        primary = customPrimary,
        onPrimary = CustomAccent.contrastOn(customPrimary),
        primaryContainer = customPrimary.copy(alpha = 0.24f),
        onPrimaryContainer = customPrimary,
        secondary = customSecondary,
        onSecondary = CustomAccent.contrastOn(customSecondary),
        secondaryContainer = customSecondary.copy(alpha = 0.24f),
        onSecondaryContainer = customSecondary,
        tertiary = customSecondary,
        onTertiary = CustomAccent.contrastOn(customSecondary),
    )
}
