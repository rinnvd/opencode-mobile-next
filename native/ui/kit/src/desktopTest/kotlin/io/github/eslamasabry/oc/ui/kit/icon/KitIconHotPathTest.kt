package io.github.eslamasabry.oc.ui.kit.icon

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import io.github.eslamasabry.oc.ui.design.effects.KitAppearance
import io.github.eslamasabry.oc.ui.design.motion.MotionLevel
import io.github.eslamasabry.oc.ui.design.type.TextTone
import io.github.eslamasabry.oc.ui.kit.FakeKitPlatform
import io.github.eslamasabry.oc.ui.kit.KitPlatformScope
import io.github.eslamasabry.oc.ui.kit.KitTheme
import io.github.eslamasabry.oc.ui.kit.foundation.KitLayoutMarks
import io.github.eslamasabry.oc.ui.kit.platform.KitPlatform
import io.github.eslamasabry.oc.ui.kit.platform.KitSystemSignals
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class CountingSignalsPlatform : KitPlatform by FakeKitPlatform() {
    val backing = MutableStateFlow(KitSystemSignals())
    var collectCalls = 0
        private set

    override val signals: StateFlow<KitSystemSignals> =
        object : StateFlow<KitSystemSignals> by backing {
            override suspend fun collect(collector: FlowCollector<KitSystemSignals>): Nothing {
                collectCalls++
                backing.collect(collector)
            }
        }
}

@OptIn(ExperimentalTestApi::class)
class KitIconHotPathTest {
    @Test
    fun `B-KIT-ICON-HOT icons draw vectors and subscribe to signals only through KitTheme`() =
        runComposeUiTest {
            val platform = CountingSignalsPlatform()
            var tone by mutableStateOf(TextTone.Primary)
            setContent {
                KitTheme(KitAppearance(motion = MotionLevel.Off), platform, "en", stillFrame = true) {
                    Column {
                        KitIcon(KitIcons.star, Modifier.testTag("icon-0"), tone = tone)
                        KitIcon(KitIcons.check, Modifier.testTag("icon-1"))
                        KitIcon(KitIcons.add, Modifier.testTag("icon-2"), label = "Add")
                        KitIcon(KitIcons.close, Modifier.testTag("icon-3"))
                        KitIcon(KitIcons.workspaceSelected, Modifier.testTag("icon-4"))
                    }
                }
            }
            waitForIdle()

            assertEquals(1, platform.collectCalls, "only KitTheme should collect platform.signals, not each KitIcon")

            fun configOf(tag: String) = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config

            assertEquals(KitIcons.star.name, configOf("icon-0").getOrNull(KitLayoutMarks.GlyphName))
            assertEquals(24f, configOf("icon-0").getOrNull(KitLayoutMarks.GlyphSize))
            assertNull(configOf("icon-0").getOrNull(SemanticsProperties.Text), "an icon must not draw font text")
            assertEquals(KitIcons.add.name, configOf("icon-2").getOrNull(KitLayoutMarks.GlyphName))
            assertEquals(listOf("Add"), configOf("icon-2").getOrNull(SemanticsProperties.ContentDescription))

            val duotone = onNodeWithTag("icon-4", useUnmergedTree = true).fetchSemanticsNode()
            assertEquals(KitIcons.workspaceSelected.name, duotone.config.getOrNull(KitLayoutMarks.GlyphName))
            assertTrue(duotone.children.isEmpty(), "a duotone icon draws as one vector node")

            tone = TextTone.Accent
            waitForIdle()
            assertEquals(KitIcons.star.name, configOf("icon-0").getOrNull(KitLayoutMarks.GlyphName))
            assertNull(configOf("icon-0").getOrNull(SemanticsProperties.Text))

            platform.backing.value = KitSystemSignals(highContrast = true)
            waitForIdle()
            val after = onNodeWithTag("icon-4", useUnmergedTree = true).fetchSemanticsNode()
            assertTrue(after.children.isEmpty())
            assertEquals(KitIcons.workspaceSelected.name, after.config.getOrNull(KitLayoutMarks.GlyphName))
            assertEquals(1, platform.collectCalls, "signal updates must not create additional collectors")
        }

    @Test
    fun `B-KIT-ICON-SCOPE nested KitPlatformScope keeps vector icons with no glyph text`() =
        runComposeUiTest {
            val outer = FakeKitPlatform(KitSystemSignals(highContrast = false))
            val inner = FakeKitPlatform(KitSystemSignals(highContrast = true))
            setContent {
                KitTheme(KitAppearance(motion = MotionLevel.Off), outer, "en", stillFrame = true) {
                    Column {
                        KitIcon(KitIcons.workspaceSelected, Modifier.testTag("outer-icon"))
                        KitPlatformScope(inner) {
                            KitIcon(KitIcons.workspaceSelected, Modifier.testTag("inner-icon"))
                        }
                    }
                }
            }
            waitForIdle()
            for (tag in listOf("outer-icon", "inner-icon")) {
                val node = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
                assertEquals(KitIcons.workspaceSelected.name, node.config.getOrNull(KitLayoutMarks.GlyphName), tag)
                assertEquals(24f, node.config.getOrNull(KitLayoutMarks.GlyphSize), tag)
                assertTrue(node.children.isEmpty(), "$tag draws as one vector node")
                assertNull(node.config.getOrNull(SemanticsProperties.Text), "$tag must not draw font text")
            }
        }
}
