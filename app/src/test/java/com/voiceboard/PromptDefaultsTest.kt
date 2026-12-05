package com.voiceboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PromptDefaultsTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun mainPromptIsTheNewMessengerEditor() {
        val prompt = app.getString(R.string.default_prompt)

        assertTrue(prompt.startsWith("Ты редактор расшифровки устной речи для мессенджера."))
        assertTrue(prompt.contains("Правила:\n1."))
        assertTrue(prompt.contains("Примеры:\nЧерновик:"))
        assertTrue(prompt.contains("Давай лучше в пятницу."))
        assertTrue(prompt.contains("Не опаздывай."))
        assertFalse("the legacy default must not remain the shipped default",
            prompt == app.getString(R.string.legacy_default_prompt))
    }

    @Test
    fun magicWandPromptStaysASeparateVisibleDefault() {
        val magic = app.getString(R.string.magic_prompt)

        assertTrue(magic.startsWith("Ты — корректор уже готового текста."))
        assertTrue(magic.contains("короткий дефис"))
        assertNotEquals(app.getString(R.string.default_prompt), magic)
    }

    @Test
    fun legacyPromptKeepsTheOldOpeningForMigration() {
        assertTrue(
            app.getString(R.string.legacy_default_prompt)
                .startsWith("Ты — редактор расшифровок устной речи.")
        )
    }
}
