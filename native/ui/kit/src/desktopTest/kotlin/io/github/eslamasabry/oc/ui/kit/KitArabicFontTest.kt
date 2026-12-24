package io.github.eslamasabry.oc.ui.kit

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import io.github.eslamasabry.oc.ui.design.type.TypeFamily
import io.github.eslamasabry.oc.ui.design.type.TypeRole
import io.github.eslamasabry.oc.ui.design.type.TypeScale
import io.github.eslamasabry.oc.ui.kit.theme.KitFontFamilies
import io.github.eslamasabry.oc.ui.kit.theme.KitTypography
import io.github.eslamasabry.oc.ui.kit.theme.rememberKitFonts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The app bundles no fonts: every locale draws in the device's system sans and monospace families. */
@OptIn(ExperimentalTestApi::class)
class KitArabicFontTest {
    private fun fonts(block: (arabic: KitFontFamilies, latin: KitFontFamilies) -> Unit) =
        runComposeUiTest {
            lateinit var arabic: KitFontFamilies
            lateinit var latin: KitFontFamilies
            setContent {
                arabic = rememberKitFonts(arabic = true)
                latin = rememberKitFonts(arabic = false)
            }
            waitForIdle()
            block(arabic, latin)
        }

    @Test
    fun `B-KIT-003 both locales use system sans and monospace with no bundled font files`() =
        fonts { arabic, latin ->
            for (families in listOf(arabic, latin)) {
                assertEquals(FontFamily.SansSerif, families.sans)
                assertEquals(FontFamily.Monospace, families.mono)
                assertFalse(families.sans is FontListFontFamily, "sans must not be a bundled font list")
                assertFalse(families.mono is FontListFontFamily, "mono must not be a bundled font list")
            }
        }

    @Test
    fun `B-KIT-003 every role uses the system family its type scale names`() {
        val typography = KitTypography(KitFontFamilies(FontFamily.SansSerif, FontFamily.Monospace), arabic = false)
        for (role in TypeRole.entries) {
            val expected =
                if (TypeScale.of(role).family == TypeFamily.Mono) FontFamily.Monospace else FontFamily.SansSerif
            assertEquals(expected, typography.style(role).fontFamily, "$role")
        }
    }

    @Test
    fun `B-KIT-003 Arabic keeps zero tracking on every role so cursive shaping stays joined`() {
        TypeRole.entries.forEach { role ->
            assertEquals(0f, TypeScale.forLocale(role, arabic = true).trackingSp, "$role")
            assertEquals(TypeScale.of(role), TypeScale.forLocale(role, arabic = false), "$role")
        }
    }
}
