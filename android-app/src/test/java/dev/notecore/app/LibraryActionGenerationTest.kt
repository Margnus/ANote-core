package dev.notecore.app

import android.app.AlertDialog
import android.app.Application
import android.os.Looper
import android.widget.TextView
import dev.notecore.canvas.prototype.BoundedOwnerExecutor
import java.nio.file.Files
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowToast
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class LibraryActionGenerationTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    private fun executor(store: NoteStore): BoundedOwnerExecutor {
        @Suppress("UNCHECKED_CAST")
        return NoteStore::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(store) as BoundedOwnerExecutor
    }

    private fun requestsField() = NoteStore::class.java.getDeclaredField("requestsInFlight")
        .apply { isAccessible = true }

    private fun await(predicate: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!predicate() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(true, predicate(), "Worker/main delivery timed out")
    }

    private fun withActivity(block: (MainActivity, NoteStore) -> Unit) {
        val directory = Files.createTempDirectory("library-generation-").toFile()
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        NoteStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, store)
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            await { executor(store).status().entries.isEmpty() }
            ShadowToast.reset()
            block(controller.get(), store)
        } finally {
            controller.pause().stop().destroy()
            NoteStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
            store.stopTestBackend()
            await { store.ownerRetirementStatus().workerStopped }
            directory.deleteRecursively()
        }
    }

    private fun generation(activity: MainActivity): Long =
        MainActivity::class.java.getDeclaredField("viewGeneration").apply { isAccessible = true }
            .getLong(activity)

    private fun advanceGeneration(activity: MainActivity) {
        MainActivity::class.java.getDeclaredField("viewGeneration").apply { isAccessible = true }
            .setLong(activity, generation(activity) + 1)
    }

    private fun status(activity: MainActivity): TextView =
        MainActivity::class.java.getDeclaredField("status").apply { isAccessible = true }.get(activity) as TextView

    private fun showActions(activity: MainActivity, note: NoteSummary) {
        MainActivity::class.java.getDeclaredMethod("showNoteActions", NoteSummary::class.java)
            .apply { isAccessible = true }.invoke(activity, note)
    }

    private fun latestDialog(): AlertDialog = assertNotNull(ShadowAlertDialog.getLatestAlertDialog())

    private fun activeNote() = NoteSummary("library-generation-note", "Old title", modified = 1L)

    @Test fun libraryDoesNotAutoFocusSearchButStillAcceptsExplicitFocus() = withActivity { activity, _ ->
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
            .getChildAt(0) as android.view.ViewGroup
        val search = (0 until root.childCount).map { root.getChildAt(it) }.filterIsInstance<android.widget.EditText>().single()
        assertEquals("NoteCore", (root.findFocus() as TextView).text.toString())
        assertEquals(true, search.requestFocus())
        assertEquals(true, search.hasFocus())
    }

    @Test fun staleFailureAndSuccessCannotDisturbCurrentLibraryPage() = withActivity { activity, _ ->
        var successes = 0
        activity.receiveLibraryStorageResult(generation(activity) - 1, "stale failure") { successes++ }
        activity.receiveLibraryStorageResult(generation(activity) - 1, null) { successes++ }

        assertEquals(0, successes)
        assertEquals("", status(activity).text.toString())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun currentLibraryResultStillDeliversFailureAndSuccess() = withActivity { activity, _ ->
        var successes = 0
        activity.receiveLibraryStorageResult(generation(activity), null) { successes++ }
        assertEquals(1, successes)

        activity.receiveLibraryStorageResult(generation(activity), "current failure") {}
        assertEquals("current failure", status(activity).text.toString())
        assertEquals("current failure", ShadowToast.getTextOfLatestToast())
    }

    @Test fun staleActionDialogCannotSubmitAfterPageChange() = withActivity { activity, store ->
        showActions(activity, activeNote())
        shadowOf(latestDialog()).clickOnItem(1)
        val confirmation = latestDialog()
        advanceGeneration(activity)

        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).runOneTask()

        assertEquals(0, requestsField().getInt(store), "A stale dialog must not submit a trash write")
        await { requestsField().getInt(store) == 0 && executor(store).status().entries.isEmpty() }
        assertEquals("", status(activity).text.toString())
    }

    @Test fun realRenameResultUsesViewGenerationGate() = withActivity { activity, store ->
        showActions(activity, activeNote())
        shadowOf(latestDialog()).clickOnItem(0)
        shadowOf(Looper.getMainLooper()).idle()
        val rename = latestDialog()
        rename.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).runOneTask()
        assertEquals(1, requestsField().getInt(store), "Rename must be admitted before invalidating the view")

        advanceGeneration(activity)
        await { requestsField().getInt(store) == 0 && executor(store).status().entries.isEmpty() }

        assertEquals("", status(activity).text.toString())
        assertEquals(0, ShadowToast.shownToastCount())
    }
}
