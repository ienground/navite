package zone.ien.navite

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.UIKit.UIControlEventValueChanged
import platform.UIKit.UIScreen
import platform.UIKit.UIView
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalForeignApi::class)
class ScrollProxyTest {
    @Test
    fun refreshControlStopsWhenActiveOwnerDetachesAndIsRemovedWithLastOwner() {
        val proxy = ScrollProxy()
        val window = UIWindow(frame = UIScreen.mainScreen.bounds)
        window.rootViewController = UIViewController().apply { view = proxy.scrollView }
        window.makeKeyAndVisible()
        try {
            NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.1))
            val first = Any()
            val second = Any()
            var calls = 0
            proxy.attachRefresh(first) { calls++ }
            val control = assertNotNull(proxy.scrollView.refreshControl)
            proxy.attachRefresh(second) { calls += 10 }
            control.beginRefreshing()
            control.sendActionsForControlEvents(UIControlEventValueChanged)
            assertEquals(10, calls)
            assertTrue(control.refreshing, "등록을 해제하기 전에 새로고침이 진행 중이어야 합니다.")
            proxy.detachRefresh(second)
            assertFalse(control.refreshing, "활성 등록이 해제되면 진행 표시를 종료해야 합니다.")
            assertEquals(control, proxy.scrollView.refreshControl)
            control.sendActionsForControlEvents(UIControlEventValueChanged)
            assertEquals(11, calls)
            proxy.detachRefresh(first)
            assertNull(proxy.scrollView.refreshControl)
            control.sendActionsForControlEvents(UIControlEventValueChanged)
            assertEquals(11, calls)
        } finally {
            window.hidden = true
            window.rootViewController = null
        }
    }

    @Test
    fun overscrollKeepsScreenAndFixedBarsInViewport() {
        val proxy = ScrollProxy()
        proxy.scrollView.setFrame(CGRectMake(0.0, 0.0, 320.0, 600.0))
        val screen = UIView(frame = CGRectMake(0.0, 0.0, 320.0, 600.0))
        proxy.scrollView.addSubview(screen)
        proxy.pinnedView = screen
        val attachment = proxy.attach(Color.Unspecified) { it }
        attachment.onContentLayout(ContentLayout(0.0, true, 0.0, true, false, 300.0))
        for ((offset, bounce) in listOf(-60.0 to 60.0, 0.0 to 0.0, 150.0 to 0.0, 300.0 to 0.0, 340.0 to -40.0)) {
            proxy.scrollView.setContentOffset(CGPointMake(0.0, offset), animated = false)
            proxy.updateInsets()
            val viewportY = proxy.scrollView.bounds.useContents { origin.y }
            assertEquals(viewportY, screen.frame.useContents { origin.y }, 0.01)
            assertEquals(bounce, proxy.overscrollOffset, 0.01)
        }
        attachment.detach()
        assertEquals(0.0, proxy.overscrollOffset, 0.01)
    }
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun reversedListFollowsNativeOffsetFromTheBottomInBothDirections() = runComposeUiTest {
        val proxy = ScrollProxy()
        val state = LazyListState()
        val itemCount = 50
        runOnUiThread {
            proxy.scrollView.setFrame(CGRectMake(0.0, 0.0, 320.0, 300.0))
        }
        setContent {
            CompositionLocalProvider(LocalNativeScrollHost provides proxy) {
                val scroll = rememberNativeScroll(state)
                LazyColumn(
                    modifier = Modifier.size(320.dp, 300.dp),
                    state = state,
                    reverseLayout = true,
                    userScrollEnabled = scroll.userScrollEnabled,
                ) {
                    items(itemCount, key = { it }) { index ->
                        Box(Modifier.height((48 + index % 3 * 8).dp).testTag("row-$index"))
                    }
                }
            }
        }
        val bottom = runOnIdle {
            proxy.scrollView.contentOffset.useContents { y }.also { assertTrue(it > 0) }
        }
        val start = onNodeWithTag("row-0").getUnclippedBoundsInRoot().top
        runOnIdle { proxy.scrollView.setContentOffset(CGPointMake(0.0, bottom - 24.0), animated = false) }
        assertEquals(start + 24.dp, onNodeWithTag("row-0").getUnclippedBoundsInRoot().top)
        runOnIdle { proxy.scrollView.setContentOffset(CGPointMake(0.0, bottom), animated = false) }
        assertEquals(start, onNodeWithTag("row-0").getUnclippedBoundsInRoot().top)

        runOnIdle { state.requestScrollToItem(itemCount - 1) }
        runOnIdle {
            assertFalse(state.canScrollForward)
            assertEquals(0.0, proxy.scrollView.contentOffset.useContents { y }, 1.0)
        }
        runOnIdle { state.requestScrollToItem(0) }
        runOnIdle {
            assertFalse(state.canScrollBackward)
            val maximum = proxy.scrollView.contentSize.useContents { height } -
                proxy.scrollView.bounds.useContents { size.height }
            assertEquals(maximum, proxy.scrollView.contentOffset.useContents { y }, 1.0)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun statusBarScrollReachesThePhysicalTopOfALongReversedList() = runComposeUiTest {
        val proxy = ScrollProxy()
        val state = LazyListState()
        val itemCount = 80
        runOnUiThread {
            proxy.scrollView.setFrame(CGRectMake(0.0, 0.0, 320.0, 300.0))
        }
        setContent {
            CompositionLocalProvider(LocalNativeScrollHost provides proxy) {
                val scroll = rememberNativeScroll(state)
                LazyColumn(
                    modifier = Modifier.size(320.dp, 300.dp),
                    state = state,
                    reverseLayout = true,
                    userScrollEnabled = scroll.userScrollEnabled,
                ) {
                    items(itemCount) { index ->
                        Box(Modifier.height(if (index == itemCount - 1) 640.dp else 56.dp))
                    }
                }
            }
        }

        runOnIdle {
            assertTrue(state.canScrollForward)
            assertTrue(proxy.scrollView.contentOffset.useContents { y } > 0.0)
            val delegate = assertNotNull(proxy.scrollView.delegate)
            val useNativeAnimation = delegate.scrollViewShouldScrollToTop(proxy.scrollView)
            assertFalse(useNativeAnimation, "임시 높이를 대상으로 UIKit 애니메이션을 시작하면 안 됩니다.")
        }

        runOnIdle {
            assertFalse(state.canScrollForward, "뷰포트보다 긴 마지막 항목의 위쪽 끝에 도달해야 합니다.")
            assertEquals(itemCount - 1, state.firstVisibleItemIndex)
            assertEquals(0.0, proxy.scrollView.contentOffset.useContents { y }, 1.0)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun sharedContentMovesWithoutPerScreenModifierAndKeepsBottomBarFixed() = runComposeUiTest {
        val proxy = ScrollProxy()
        runOnUiThread {
            proxy.scrollView.setFrame(CGRectMake(0.0, 0.0, 320.0, 600.0))
            proxy.pinnedView = UIView(frame = CGRectMake(0.0, 0.0, 320.0, 600.0))
            proxy.attach(Color.Unspecified) { it }
                .onContentLayout(ContentLayout(0.0, true, 0.0, true, false, 300.0))
        }
        setContent {
            CompositionLocalProvider(LocalNativeScrollHost provides proxy) {
                NativeScrollContent {
                    Column(Modifier.size(200.dp, 300.dp)) {
                        NativeScrollContent(Modifier.weight(1f)) {
                            NativeScrollContent(Modifier.fillMaxSize()) {
                                Box(Modifier.fillMaxSize().testTag("content"))
                            }
                        }
                        Box(Modifier.height(48.dp).testTag("bottomBar"))
                    }
                }
            }
        }
        val contentTop = onNodeWithTag("content").getUnclippedBoundsInRoot().top
        val barTop = onNodeWithTag("bottomBar").getUnclippedBoundsInRoot().top
        for ((offset, bounce) in listOf(-60.0 to 60.dp, 0.0 to 0.dp, 340.0 to (-40).dp)) {
            runOnIdle {
                proxy.scrollView.setContentOffset(CGPointMake(0.0, offset), animated = false)
                proxy.updateInsets()
            }
            assertEquals(contentTop + bounce, onNodeWithTag("content").getUnclippedBoundsInRoot().top)
            assertEquals(barTop, onNodeWithTag("bottomBar").getUnclippedBoundsInRoot().top)
        }
    }

}
