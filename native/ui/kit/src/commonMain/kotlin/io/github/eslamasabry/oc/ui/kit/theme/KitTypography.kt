package io.github.eslamasabry.oc.ui.kit.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp
import io.github.eslamasabry.oc.ui.design.type.TypeFamily
import io.github.eslamasabry.oc.ui.design.type.TypeRole
import io.github.eslamasabry.oc.ui.design.type.TypeScale

@Immutable
public class KitFontFamilies(public val sans: FontFamily, public val mono: FontFamily)

/**
 * The platform's own sans and monospace families. No font files are bundled in the app; the system font stack covers
 * Latin and Arabic alike, and [TypeScale.forLocale] keeps Arabic tracking at zero so cursive shaping stays joined.
 */
@Composable
internal fun rememberKitFonts(arabic: Boolean): KitFontFamilies =
    remember(arabic) { KitFontFamilies(FontFamily.SansSerif, FontFamily.Monospace) }

/** One `TextStyle` per role, built once per (fonts, locale). Proportional leading = Flutter's default distribution. */
@Immutable
public class KitTypography internal constructor(private val fonts: KitFontFamilies, private val arabic: Boolean) {
    private val styles: Map<TypeRole, TextStyle> = TypeRole.entries.associateWith(::build)

    public fun style(role: TypeRole): TextStyle = styles.getValue(role)

    private fun build(role: TypeRole): TextStyle {
        val spec = TypeScale.forLocale(role, arabic)
        return TextStyle(
            fontFamily = if (spec.family == TypeFamily.Mono) fonts.mono else fonts.sans,
            fontSize = spec.sizeSp.sp,
            lineHeight = spec.lineHeightSp.sp,
            fontWeight = FontWeight(spec.weight),
            letterSpacing = spec.trackingSp.sp,
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Proportional, LineHeightStyle.Trim.None),
        )
    }
}
