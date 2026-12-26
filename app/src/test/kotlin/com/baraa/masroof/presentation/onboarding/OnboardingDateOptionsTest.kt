package com.baraa.masroof.presentation.onboarding

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.baraa.masroof.R
import com.baraa.masroof.ui.theme.MasroofTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OnboardingDateOptionsTest {
    @Test
    fun theRowThatHoldsAPeriodsWordsIsItsOneRadioAndSelectsIt() {
        val chosen = mutableListOf<ImportDateOption>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            MasroofTheme {
                OnboardingScreen(OnboardingUiState(step = OnboardingStep.IMPORT_DATE, selectedDateOption = ImportDateOption.LAST_30_DAYS),
                    onStart = {}, onRequestPermissions = {}, onOpenAppSettings = {}, onRequestRestoreBackup = {},
                    onRestorePassphraseChange = {}, onClearBackupError = {}, onSelectDateOption = { chosen += it }, onSelectCustomDate = {},
                    onStartImport = {}, onSetAccountOwned = {}, onSetAccountExternal = {}, onSetCardOwned = {}, onSetCardExternal = {},
                    onFinalize = {}, onEnterApp = {})
            }
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val radios = root(activity.window.decorView)!!.semanticsOwner.rootSemanticsNode.all()
            .filter { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton }
        val labels = listOf(R.string.onboarding_date_current_month, R.string.onboarding_date_last_30, R.string.onboarding_date_last_27)
            .map(activity::getString)
        assertEquals(labels, radios.map { it.config.getOrNull(SemanticsProperties.Text)?.joinToString { text -> text.text } })
        assertEquals(listOf(false, true, false), radios.map { it.config.getOrNull(SemanticsProperties.Selected) })
        radios.forEach { it.config[SemanticsActions.OnClick].action!!.invoke() }
        assertEquals(listOf(ImportDateOption.CURRENT_MONTH_START, ImportDateOption.LAST_30_DAYS, ImportDateOption.LAST_27TH), chosen)
    }

    private fun root(view: View): RootForTest? = view as? RootForTest
        ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { root(group.getChildAt(it)) } }

    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }
}
