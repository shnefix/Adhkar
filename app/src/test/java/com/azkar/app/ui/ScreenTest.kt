package com.azkar.app.ui

import android.Manifest
import android.appwidget.AppWidgetManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.test.core.app.ApplicationProvider
import com.azkar.app.AzkarApp
import com.azkar.app.MainActivity
import com.azkar.app.R
import com.azkar.app.data.AppPrefs
import com.azkar.app.data.DefaultFolders
import com.azkar.app.data.Store
import com.azkar.app.data.Tracking
import com.azkar.app.update.Updates
import com.azkar.app.widgets.AzkarWidgetFamily
import com.azkar.app.widgets.NewWidgetUpdater
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The real app on the PC (Robolectric): a new install opens on Home and is used the way a person would. [Store] is one
 * object per process, so each class here has a single test (Gradle gives every class its own process).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AzkarApp::class, qualifiers = "en-w411dp-h891dp")
abstract class ScreenTest {
    protected lateinit var activity: MainActivity

    protected val screen: Fragment? get() = activity.supportFragmentManager.findFragmentById(R.id.container)

    /** Opens the app as a new user, without the GitHub update check. */
    protected fun open() {
        val app = ApplicationProvider.getApplicationContext<AzkarApp>()
        Updates.setAutoCheck(app, false)
        runBlocking { Store.awaitReady() }
        activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        waitFor("Home") { screen is HomeFragment && find(R.id.sections)?.let { (it as ViewGroup).childCount > 0 } == true }
    }

    protected fun find(id: Int): View? = activity.findViewById(id)

    protected fun click(v: View?) { assertNotNull(v); v!!.performClick(); settle() }

    /** Runs the animations and messages that are due. */
    protected fun settle() = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))

    protected fun waitFor(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!ok()) {
            check(System.currentTimeMillis() < end) { "$what never appeared; showing $screen" }
            settle()
            Thread.sleep(20)
        }
    }

    protected fun texts(v: View): List<TextView> = when (v) {
        is TextView -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        else -> emptyList()
    }

    /** The folder card on Home named [name]. */
    protected fun card(name: String): View {
        var v: View = texts(find(R.id.sections)!!).first { it.text.toString() == name }
        while (!v.hasOnClickListeners()) v = v.parent as View
        return v
    }
}

class ReadFolderScreenTest : ScreenTest() {
    @Test
    fun homeOpensTheReaderAndFinishingAFolderReturnsHome() {
        open()
        val id = DefaultFolders.MORNING
        val name = Store.folderName(id)
        val items = Store.readerItems(id)
        Tracking.setTracked(id, true)
        assertTrue(texts(card(name)).any { it.text.contains("${items.size}") })   // the count under the name

        click(card(name))
        assertTrue(screen is ReaderFragment)
        val swipe = find(R.id.swipe) as SwipeLayout

        // The second zikr, then out: Home -> the folder again resumes there (this folder remembers its position).
        repeat(items[0].target) { if (items[0].target > 1) click(find(R.id.ring)) }
        swipe.next(); settle()
        assertEquals(items[1].arabic, (find(R.id.ar) as TextView).text.toString())
        click(find(R.id.btn_back))
        assertTrue(screen is HomeFragment)
        click(card(name))
        assertEquals(items[1].arabic, (find(R.id.ar) as TextView).text.toString())

        val reader = find(R.id.swipe) as SwipeLayout
        for (i in 1 until items.size) {
            assertEquals(items[i].arabic, (find(R.id.ar) as TextView).text.toString())
            if (items[i].target > 1) {
                if (i == items.lastIndex) { reader.next(); settle(); assertTrue(screen is ReaderFragment) }   // not done yet
                repeat(items[i].target) { click(find(R.id.ring)) }
            }
            reader.next(); settle()
        }
        assertTrue(screen is HomeFragment)
        assertNull(AppPrefs.savedPosition(id))
        assertEquals(Tracking.Progress(items.size, items.size), Tracking.today(id))
    }
}

class JumpAheadScreenTest : ScreenTest() {
    @Test
    fun azkarJumpedOverAreNotCountedAsRead() {
        open()
        val id = DefaultFolders.MORNING
        val items = Store.readerItems(id)
        click(card(Store.folderName(id)))
        val swipe = find(R.id.swipe) as SwipeLayout
        swipe.next(); settle()
        assertEquals(1, Tracking.today(id)?.done)
        (find(R.id.segs) as ReaderScrubber).onPick!!(items.size - 3); settle()
        swipe.next(); settle()
        assertEquals(items[items.size - 2].arabic, (find(R.id.ar) as TextView).text.toString())
        assertEquals(1, Tracking.today(id)?.done)
    }
}

class RemindersCardScreenTest : ScreenTest() {
    @Test
    fun newUserIsAskedToTurnOnRemindersUntilTheyAnswer() {
        open()
        val card = { find(R.id.reminders_card)!!.visibility == View.VISIBLE }
        assertTrue(card())
        click(find(R.id.btn_reminders_on))
        assertTrue(shadowOf(activity).lastRequestedPermission?.requestedPermissions.orEmpty().contains(Manifest.permission.POST_NOTIFICATIONS))
        click(find(R.id.btn_reminders_later))
        assertFalse(card())
        activity.openTab(Tab.LIBRARY); settle()
        activity.openTab(Tab.HOME); settle()
        assertFalse(card())
    }
}

class WidgetEditorScreenTest : ScreenTest() {
    @Test
    fun editorShowsEveryTabAndMovesBetweenWidgets() {
        val app = ApplicationProvider.getApplicationContext<AzkarApp>()
        open()
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val families = AzkarWidgetFamily.values().filter { !it.tracking }.take(2)
        families.forEach { manager.createWidget(NewWidgetUpdater.providerClass(it).asSubclass(android.appwidget.AppWidgetProvider::class.java), android.R.layout.simple_list_item_1) }
        manager.createWidget(com.azkar.app.widgets.SmallWidgetProvider::class.java, android.R.layout.simple_list_item_1)
        settle()
        click(find(R.id.nav_widgets))
        assertTrue(screen is WidgetEditorFragment)
        val title = { (find(R.id.editor_widget_name) as TextView).text.toString() }
        val tabs = { find(R.id.editor_tabs) as LinearLayout }
        val seen = LinkedHashSet<String>()
        repeat(3) {
            seen += title()
            for (t in 0 until tabs().childCount) {
                click(tabs().getChildAt(t))
                assertTrue(texts(find(R.id.tab_content)!!).isNotEmpty())
            }
            click(find(R.id.mini_next))
        }
        assertEquals(3, seen.size)
        click(find(R.id.mini_prev))
        assertTrue(title() in seen)
    }
}
