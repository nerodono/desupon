package moe.desupon.feature.home

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import moe.desupon.data.location.ProbeState
import moe.desupon.model.node.NodeId
import moe.desupon.model.selection.LocationChoice
import moe.desupon.model.selection.SetId
import moe.desupon.ui.theme.DesuponTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocationSheetInteractionTest {
    @get:Rule
    val rule = createComposeRule()

    private val server = NodeRow(NodeId("amsterdam"), "Amsterdam 1", null, ProbeState.OK, 70, false, null)
    private val country = CountryRow("NL", "Нидерланды", "🇳🇱", false, ProbeState.OK, 70, false, listOf(server))
    private val shown = mutableStateOf(
        LocationSheetState(
            sets = listOf(SetChip(SetId.ALL, null, true)),
            refreshing = false,
            whitelistBanner = false,
            anySelected = true,
            pinnedOutside = null,
            countries = listOf(country),
            other = emptyList(),
        ),
    )
    private val choices = mutableListOf<LocationChoice>()

    private fun show() {
        rule.setContent {
            DesuponTheme(desuMode = false) {
                Surface(Modifier.fillMaxSize()) {
                    LocationSheetContent(
                        state = shown.value,
                        onRefresh = {},
                        onSelectSet = {},
                        onManageSets = null,
                        onSelect = { choices += it },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }

    private fun radio() = rule.onNodeWithContentDescription("Выбрать страну: ${country.name}")

    private fun accordion() = rule.onNode(hasText(country.name) and hasClickAction())

    private fun tapText(text: String) {
        rule.onNodeWithText(text, useUnmergedTree = true).performTouchInput { click() }
    }

    private fun tapArrow() {
        val target = accordion()
        val width = target.fetchSemanticsNode().boundsInRoot.width
        // The decorative arrow has no separate accessibility node or click handler.
        val arrowInset = with(rule.density) { 36.dp.toPx() }
        target.performTouchInput { click(Offset(width - arrowInset, center.y)) }
    }

    private fun assertExpanded(expanded: Boolean) {
        val node = rule.onNodeWithText(server.name)
        if (expanded) node.assertExists() else node.assertDoesNotExist()
        accordion()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, if (expanded) "Развёрнуто" else "Свёрнуто"))
            .assert(SemanticsMatcher("labels the expansion action") {
                it.config[SemanticsActions.OnClick].label == if (expanded) "Скрыть серверы" else "Показать серверы"
            })
    }

    @Test
    fun `left radio selects the country without changing expansion and reflects selection`() {
        show()
        radio()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsNotSelected()
        assertExpanded(false)

        radio().performTouchInput { click() }
        assertEquals(listOf<LocationChoice>(LocationChoice.country("NL")), choices)
        assertExpanded(false)

        rule.runOnIdle {
            shown.value = shown.value.copy(anySelected = false, countries = listOf(country.copy(selected = true)))
        }
        radio().assertIsSelected()
        tapText(country.name)
        assertExpanded(true)

        radio().performTouchInput { click() }
        assertEquals(listOf<LocationChoice>(LocationChoice.country("NL"), LocationChoice.country("NL")), choices)
        assertExpanded(true)
    }

    @Test
    fun `flag name and arrow each toggle servers without selecting the country`() {
        show()
        assertExpanded(false)

        val targets = listOf<() -> Unit>(
            { tapText(requireNotNull(country.flag)) },
            { tapText(country.name) },
            { tapArrow() },
        )
        for (tap in targets) {
            tap()
            assertExpanded(true)
            assertEquals(emptyList(), choices)
            radio().assertIsNotSelected()

            tap()
            assertExpanded(false)
            assertEquals(emptyList(), choices)
        }
    }

    @Test
    fun `a server can be selected after expanding its country`() {
        show()
        tapText(country.name)
        assertExpanded(true)
        assertEquals(emptyList(), choices)

        tapText(server.name)
        assertEquals(listOf<LocationChoice>(LocationChoice.Node(server.id)), choices)
        radio().assertIsNotSelected()
        assertExpanded(true)
    }
}
