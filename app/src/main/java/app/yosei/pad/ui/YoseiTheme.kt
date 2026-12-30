package app.yosei.pad.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import app.yosei.pad.input.PinchTarget
import app.yosei.pad.input.TouchMode
import app.yosei.pad.protocol.AudioDestination
import app.yosei.pad.protocol.QualityMode
import app.yosei.pad.protocol.PictureBook

enum class YoseiThemeStyle(val labelZh: String, val labelEn: String) {
    BRONZE("青铜", "Bronze"),
    TIDE("潮汐", "Tide"),
    SAGE("森绿", "Sage"),
    GRAPHITE("石墨", "Graphite")
}

enum class ControllerSkin(val label: String) {
    XBOX("Xbox"),
    PLAYSTATION("PlayStation")
}

enum class GameSessionOverlayMode(val labelZh: String, val labelEn: String) {
    OFF("关", "Off"),
    KEYS("按键", "Keys"),
    CONTROLLER("控制器", "Controller")
}

enum class ControllerInSessionPlacement(val labelZh: String, val labelEn: String) {
    ON_SCREEN("屏幕上", "On Screen"),
    CONTROLLER_ONLY("仅控制器", "Controller Only")
}

enum class ScalePreset(val labelZh: String, val labelEn: String, val scale: Double) {
    LARGER_TEXT("较大文字", "Larger Text", 2.35),
    DEFAULT("默认", "Default", 2.0),
    MORE_SPACE("更多空间", "More Space", 1.5)
}

data class YoseiPalette(
    val isDark: Boolean,
    val bgBase: Color,
    val cardSurface: Color,
    val surfaceGlass: Color,
    val surfaceElevated: Color,
    val borderSubtle: Color,
    val glassHighlight: Color,
    val accent: Color,
    val accentSoft: Color,
    val accentOnFill: Color,
    val secondary: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val controlBarBg: Color,
    val controlBarContent: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val coverTop: Color,
    val coverBottom: Color
)

private fun accentColorFor(style: YoseiThemeStyle): Color = when (style) {
    YoseiThemeStyle.BRONZE -> Color(0xFFA88668)   // Authentic Yosei iOS Bronze (§11)
    YoseiThemeStyle.TIDE -> Color(0xFF3E8BC4)
    YoseiThemeStyle.SAGE -> Color(0xFF4F9A76)
    YoseiThemeStyle.GRAPHITE -> Color(0xFF5A6270)
}

fun paletteFor(style: YoseiThemeStyle, darkMode: Boolean = false): YoseiPalette {
    val accent = accentColorFor(style)
    return if (!darkMode) {
        // Authentic iOS 26 Light + Liquid Glass palette matching plates 01–11
        YoseiPalette(
            isDark = false,
            bgBase = Color(0xFFF3F3F6),
            cardSurface = Color(0xFFFFFFFF),
            surfaceGlass = Color(0xDDF7F7FA),
            surfaceElevated = Color(0xF5FFFFFF),
            borderSubtle = Color(0x1A000000),
            glassHighlight = Color(0xB8FFFFFF),
            accent = accent,
            accentSoft = accent.copy(alpha = 0.14f),
            accentOnFill = Color.White,
            secondary = Color(0xFF5B8DB8),
            textPrimary = Color(0xFF141416),
            textSecondary = Color(0xFF6E6E73),
            controlBarBg = Color(0xFF000000),
            controlBarContent = Color(0xFFFFFFFF),
            success = Color(0xFF34C759),
            warning = Color(0xFFFF9F0A),
            danger = Color(0xFFFF3B30),
            coverTop = Color(0xFFDCE3E9),
            coverBottom = Color(0xFFBDC5CC)
        )
    } else {
        YoseiPalette(
            isDark = true,
            bgBase = Color(0xFF0E0E11),
            cardSurface = Color(0xFF1C1C20),
            surfaceGlass = Color(0xDA1E1E24),
            surfaceElevated = Color(0xF226262E),
            borderSubtle = Color(0x26FFFFFF),
            glassHighlight = Color(0x2EFFFFFF),
            accent = accent,
            accentSoft = accent.copy(alpha = 0.22f),
            accentOnFill = Color.White,
            secondary = Color(0xFF7CB6D9),
            textPrimary = Color(0xFFF5F5F7),
            textSecondary = Color(0xFF98989F),
            controlBarBg = Color(0xFF000000),
            controlBarContent = Color(0xFFFFFFFF),
            success = Color(0xFF30D158),
            warning = Color(0xFFFF9F0A),
            danger = Color(0xFFFF453A),
            coverTop = Color(0xFF2C2A27),
            coverBottom = Color(0xFF1A1918)
        )
    }
}

val LocalYoseiPalette = compositionLocalOf { paletteFor(YoseiThemeStyle.BRONZE, false) }
val LocalYoseiStrings = compositionLocalOf { yoseiStrings(AppLanguage.ZH) }

/**
 * Full preference model matching every section of yosei-interaction-spec.md (§5 & §8).
 */
data class PadPreferences(
    val language: AppLanguage = AppLanguage.ZH,
    val themeStyle: YoseiThemeStyle = YoseiThemeStyle.BRONZE,
    val darkMode: Boolean = false,
    // §8.2 Connection
    val connectOnLaunch: Boolean = false,
    val keepCellularReady: Boolean = false,
    // §5.3 & §8.3 Display Size
    val desktopSizes: DesktopSizes = DesktopSizes(),
    val refreshHz: Int = 60,
    val qualityMode: QualityMode = QualityMode.AUTOMATIC,
    val pictureBook: PictureBook = PictureBook(),
    // §5.7 Screens (default: Beside Your Mac per §5.7)
    val besideMode: Boolean = true,
    // §8.4 Windows
    val fillWindows: Boolean = true,
    // §8.5 Preview & Session Persistence
    val showMacPreview: Boolean = true,
    val keepSessionSeconds: Int = 25,
    // §5.5 & §8.6 Touch (default: Trackpad per §5.5 & §8.6)
    val touchMode: TouchMode = TouchMode.TRACKPAD,
    val directTouchWhenMouseConnected: Boolean = false,
    val holdForSecondaryClick: Boolean = true,
    // §8.7 Trackpad
    val trackpadSpeed: Float = 0.5f, // 0..1 slider -> maps to 0.7..2.4x
    val scrollSpeed: Float = 0.5f,   // 0..1 slider -> maps to 0.5..2.2x
    val naturalScrolling: Boolean = true,
    // §8.8 Pinch
    val pinchTarget: PinchTarget = PinchTarget.MAC_APP,
    // §8.9–8.11 Keyboard & Control Strip
    val showKeyboardOnTextField: Boolean = false,
    val showEscWithPhysicalKeyboard: Boolean = true,
    val controlStripVolume: Boolean = false,
    val controlStripSiri: Boolean = false,
    // §8.12 Bidirectional Clipboard (text & images; Mac<->Pad instant & on focus return, plus ordered ⌘V)
    val clipboardSync: Boolean = true,
    val sendTabletClipboardToMac: Boolean = true,
    // §5.8 Audio (default: Device so tablet plays Mac's private audio stream out of the box)
    val audioDestination: AudioDestination = AudioDestination.DEVICE,
    // §5.9 & §10 Game Controller
    val gameOverlayMode: GameSessionOverlayMode = GameSessionOverlayMode.OFF,
    val controllerRumble: Boolean = true,
    val controllerSkin: ControllerSkin = ControllerSkin.XBOX,
    val controllerPlacement: ControllerInSessionPlacement = ControllerInSessionPlacement.ON_SCREEN,
    val gamepadEnabled: Boolean = true,
    // §8.13 Haptics
    val appHaptics: Boolean = true,
    val customKeyboardHaptics: Boolean = true,
    // Transport & Auto-Unlock
    val udpEnabled: Boolean = true,
    val autoUnlockOnLockScreen: Boolean = true
) {
    val effectiveTrackpadMultiplier: Double
        get() = 0.7 + trackpadSpeed * 1.7

    val effectiveScrollMultiplier: Double
        get() = 0.5 + scrollSpeed * 1.7
}

@Composable
fun YoseiPadTheme(
    themeStyle: YoseiThemeStyle = YoseiThemeStyle.BRONZE,
    darkMode: Boolean = false,
    language: AppLanguage = AppLanguage.ZH,
    content: @Composable () -> Unit
) {
    val palette = paletteFor(themeStyle, darkMode)
    val strings = yoseiStrings(language)
    val scheme = if (darkMode) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentOnFill,
            secondary = palette.secondary,
            background = palette.bgBase,
            surface = palette.cardSurface,
            surfaceVariant = palette.surfaceElevated,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary,
            onSurfaceVariant = palette.textSecondary,
            error = palette.danger
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentOnFill,
            secondary = palette.secondary,
            background = palette.bgBase,
            surface = palette.cardSurface,
            surfaceVariant = palette.surfaceElevated,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary,
            onSurfaceVariant = palette.textSecondary,
            error = palette.danger
        )
    }

    CompositionLocalProvider(
        LocalYoseiPalette provides palette,
        LocalYoseiStrings provides strings
    ) {
        MaterialTheme(
            colorScheme = scheme,
            content = content
        )
    }
}

/**
 * Subtle warm Bronze/Paper backdrop for Home / Keys-Only screens matching Yosei iOS cleanliness.
 */
@Composable
fun YoseiAmbientBackdrop(modifier: Modifier = Modifier) {
    val palette = LocalYoseiPalette.current
    Canvas(modifier = modifier.fillMaxSize()) {
        drawRect(color = palette.bgBase)
        val r = maxOf(size.width, size.height) * 0.65f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(palette.accent.copy(alpha = if (palette.isDark) 0.14f else 0.08f), Color.Transparent),
                center = Offset(size.width * 0.85f, size.height * 0.12f),
                radius = r
            ),
            radius = r,
            center = Offset(size.width * 0.85f, size.height * 0.12f)
        )
    }
}

internal val LocalInputHardware = androidx.compose.runtime.compositionLocalOf { app.yosei.pad.input.InputHardware() }
