@file:Suppress("DEPRECATION")

package zone.ien.navite

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.LocalSystemTheme
import androidx.compose.ui.SystemTheme
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalPlatformWindowInsets
import androidx.compose.ui.platform.PlatformInsets
import androidx.compose.ui.platform.PlatformWindowInsets
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeUIViewController
import androidx.navigation3.runtime.NavEntry
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGRectIntersection
import platform.CoreGraphics.CGRectIsEmpty
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGRectUnion
import platform.CoreGraphics.CGSizeMake
import platform.UIKit.NSDirectionalRectEdgeAll
import platform.UIKit.UIEdgeInsetsMake
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIImageView
import platform.UIKit.UINavigationItemLargeTitleDisplayMode
import platform.UIKit.UITransitionContextFromViewControllerKey
import platform.UIKit.UITransitionContextFromViewKey
import platform.UIKit.UITransitionContextToViewControllerKey
import platform.UIKit.UIUserInterfaceIdiomPad
import platform.UIKit.UIUserInterfaceSizeClassRegular
import platform.UIKit.UIView
import platform.UIKit.UIViewController
import platform.UIKit.accessibilityElementsHidden
import platform.UIKit.addChildViewController
import platform.UIKit.additionalSafeAreaInsets
import platform.UIKit.didMoveToParentViewController
import platform.UIKit.hidesBottomBarWhenPushed
import platform.UIKit.navigationController
import platform.UIKit.navigationItem
import platform.UIKit.tabBarController
import platform.UIKit.transitionCoordinator
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * A view controller that shows Compose [content] as one screen of a `UINavigationController`.
 *
 * The system navigation bar tracks the screen's content: connect the primary vertical scroll
 * container with [rememberNativeScroll] and the large title collapses with the scroll, the bar
 * switches to its scrolled appearance and (iOS 26+) applies the scroll edge effect. Screens that
 * do not scroll apply [nativeContentPadding] instead.
 *
 * Bar items declared with [NativeBarItems] inside [content] become this screen's native
 * navigation bar items and toolbar. The title can also be set on the returned controller's
 * `navigationItem`. Navigation 3 apps use [NativeNavigationViewController], which creates these
 * per entry.
 */
public fun ComposeScreenViewController(content: @Composable () -> Unit): UIViewController =
    ComposeScreenController(content)

@OptIn(ExperimentalForeignApi::class, InternalComposeUiApi::class)
internal class ComposeScreenController(
    content: @Composable () -> Unit,
    private val onWillAppear: () -> Unit = {},
) : UIViewController(nibName = null, bundle = null) {

    private val proxy = ScrollProxy(::screenBottomInset)
    private val barState = NativeBarState()
    val bar = NativeBarApplier(this)
    val backHandling = NativeBackHandling(this)
    private val keyboardInset = KeyboardInset(proxy.scrollView)

    /** 엔트리의 탭 바 숨김 요청. 제목 전환과 독립적으로 반영한다. */
    var hidesTabBar: Boolean = false
    var hidesNavigationBar by mutableStateOf<Boolean?>(null)

    private var bottomInsetWithoutTabBar by mutableStateOf<Double?>(null)

    private fun tabBarHiddenForScreen(controllers: List<*>): Boolean {
        val index = controllers.indexOf(this)
        return index > 0 && controllers.subList(1, index + 1).any { controller ->
            val screen = controller as UIViewController
            (screen as? ComposeScreenController)?.hidesTabBar == true || screen.hidesBottomBarWhenPushed
        }
    }

    private fun updateBottomInset() {
        val controllers = navigationController?.viewControllers ?: return
        // UIKit removes the outgoing controller from the stack before an animated pop ends.
        if (this !in controllers) return
        val tabs = tabBarController
        bottomInsetWithoutTabBar =
            if (tabs != null && tabBarHiddenForScreen(controllers)) {
                val window = viewIfLoaded?.window ?: tabs.viewIfLoaded?.window
                window?.safeAreaInsets?.useContents { bottom }
            } else {
                null
            }
    }

    private fun screenBottomInset(adjustedBottom: Double): Double {
        val homeIndicator = bottomInsetWithoutTabBar ?: return adjustedBottom
        val navigation = navigationController
        val toolbar = navigation?.toolbar?.takeIf { !navigation.toolbarHidden && it.window != null }
        val toolbarInset = if (toolbar == null) 0.0 else {
            val viewportBottom = view.convertRect(view.bounds, toView = null).useContents { origin.y + size.height }
            val toolbarTop = toolbar.convertRect(toolbar.bounds, toView = null).useContents { origin.y }
            viewportBottom - toolbarTop
        }
        return maxOf(homeIndicator, keyboardInset.overlap, toolbarInset)
    }

    fun updateNavigationBarVisibility(animated: Boolean) {
        val hidden = hidesNavigationBar ?: return
        val navigation = navigationController ?: return
        if (navigation.navigationBarHidden != hidden) navigation.setNavigationBarHidden(hidden, animated)
    }

    fun updateTabBarVisibility(animated: Boolean, onlyIfSelected: Boolean = false) {
        val navigation = navigationController ?: return
        val tabs = tabBarController ?: return
        if (onlyIfSelected && tabs.selectedViewController != navigation) return
        val controllers = navigation.viewControllers
        if (this !in controllers) return
        updateBottomInset()
        val hidden = tabBarHiddenForScreen(controllers)
        if (tabs.tabBarHidden == hidden) return
        val traits = tabs.traitCollection
        val usesTopTabBar = traits.userInterfaceIdiom == UIUserInterfaceIdiomPad &&
            traits.horizontalSizeClass == UIUserInterfaceSizeClassRegular
        if (tabBarTransitionPending) return
        val transition = navigation.transitionCoordinator
        if ((animated || usesTopTabBar) && transition != null) {
            val destination = transition.viewControllerForKey(UITransitionContextToViewControllerKey)
            if (destination != null && destination != this) return

            tabBarTransitionPending = true
            if (usesTopTabBar) {
                val queued = transition.animateAlongsideTransition(
                    animation = if (hidden) {
                        { _ -> tabs.setTabBarHidden(true, animated = true) }
                    } else {
                        null
                    },
                    completion = { context ->
                        tabBarTransitionPending = false
                        val cancelled = context?.isCancelled() == true
                        if (tabs.selectedViewController == navigation && (cancelled || navigation.topViewController == this)) {
                            val finalHidden = if (cancelled) !hidden else hidden
                            if (tabs.tabBarHidden != finalHidden) {
                                tabs.setTabBarHidden(finalHidden, animated = !cancelled)
                            }
                        }
                    },
                )
                if (queued) return
                tabBarTransitionPending = false
                tabs.setTabBarHidden(hidden, animated = true)
                return
            }
            val tabBar = tabs.tabBar
            val tabBarScreen = if (hidden) {
                transition.viewControllerForKey(UITransitionContextFromViewControllerKey) as? ComposeScreenController
            } else {
                this
            }
            val originalInsets = tabBarScreen?.additionalSafeAreaInsets
            var snapshot: UIView? = null
            val queued = transition.animateAlongsideTransition(
                animation = {
                    UIView.performWithoutAnimation {
                        val viewport = tabBarScreen?.proxy?.pinnedView
                        var visibleBottomInset: Double? = null
                        if (viewport != null) {
                            if (!hidden) {
                                tabs.setTabBarHidden(false, animated = false)
                                tabs.view.layoutIfNeeded()
                            }
                            visibleBottomInset = tabBarScreen.view.safeAreaInsets.useContents { bottom }
                            val coveringView = if (hidden) null else transition.viewForKey(UITransitionContextFromViewKey)
                            snapshot = tabBar.renderSnapshot(navigation.view, outgoing = hidden, coveringView = coveringView)?.apply {
                                userInteractionEnabled = false
                                accessibilityElementsHidden = true
                                viewport.addSubview(this)
                            }
                        }
                        // UIKit owns the bar above the navigation stack. Keep it hidden while its
                        // image sits inside the transitioning screen's view hierarchy.
                        if (!tabs.tabBarHidden) tabs.setTabBarHidden(true, animated = false)
                        tabs.view.layoutIfNeeded()
                        if (visibleBottomInset != null && originalInsets != null && tabBarScreen != null) {
                            val hiddenBottomInset = tabBarScreen.view.safeAreaInsets.useContents { bottom }
                            val reserve = (visibleBottomInset - hiddenBottomInset).coerceAtLeast(0.0)
                            tabBarScreen.additionalSafeAreaInsets = originalInsets.useContents {
                                UIEdgeInsetsMake(top, left, bottom + reserve, right)
                            }
                        }
                    }
                },
                completion = { context ->
                    tabBarTransitionPending = false
                    UIView.performWithoutAnimation {
                        if (tabs.selectedViewController == navigation) {
                            val top = navigation.topViewController as? ComposeScreenController
                            val finalHidden = if (context?.isCancelled() == true) !hidden else
                                top?.tabBarHiddenForScreen(navigation.viewControllers) ?: hidden
                            tabs.setTabBarHidden(finalHidden, animated = false)
                        }
                        if (tabBarScreen != null && originalInsets != null) {
                            tabBarScreen.additionalSafeAreaInsets = originalInsets
                        }
                        snapshot?.removeFromSuperview()
                    }
                },
            )
            if (queued) return
            tabBarTransitionPending = false
        }
        if (tabs.tabBarHidden != hidden) tabs.setTabBarHidden(hidden, animated && (usesTopTabBar || !hidden))
    }

    private var tabBarTransitionPending = false
    private var appearance = 0L

    private fun UIView.renderSnapshot(viewport: UIView, outgoing: Boolean, coveringView: UIView?): UIImageView? {
        // Capture synchronously before hiding the real bar in this transaction.
        val barBounds = bounds
        // A floating bar may occupy only the center of its full-width host. Keep the live
        // content around it visible by clipping to the area UIKit actually uses for the bar.
        val visibleBounds = subviews.filterIsInstance<UIView>()
            .filter { !it.hidden && it.alpha > 0.0 }
            .map { CGRectIntersection(barBounds, it.convertRect(it.bounds, toView = this)) }
            .filterNot(::CGRectIsEmpty)
            .reduceOrNull { first, second -> CGRectUnion(first, second) }
        val barWidth = barBounds.useContents { size.width }
        val floatingBounds = visibleBounds?.takeIf { it.useContents { size.width < barWidth && size.width > size.height } }
        val snapshotBounds = floatingBounds ?: barBounds
        val snapshotSize = snapshotBounds.useContents {
            if (size.width <= 0.0 || size.height <= 0.0) return null
            CGSizeMake(size.width, size.height)
        }
        val backdrop = window?.takeIf { outgoing || coveringView != null }
        val wasHidden = coveringView?.hidden
        // On pop, capture the current destination behind the glass, then restore the covering view
        // in the same transaction. It remains above the snapshot throughout the animation.
        if (coveringView != null) coveringView.hidden = true
        return try {
            val image = UIGraphicsImageRenderer(size = snapshotSize).imageWithActions {
                if (backdrop == null) {
                    val (left, top) = snapshotBounds.useContents { origin.x to origin.y }
                    val destination = barBounds.useContents { CGRectMake(-left, -top, size.width, size.height) }
                    drawViewHierarchyInRect(destination, afterScreenUpdates = true)
                } else {
                    val (left, top) = convertRect(snapshotBounds, toView = backdrop).useContents { origin.x to origin.y }
                    val destination = backdrop.bounds.useContents { CGRectMake(-left, -top, size.width, size.height) }
                    backdrop.drawViewHierarchyInRect(destination, afterScreenUpdates = coveringView != null)
                }
            }
            UIImageView(image = image).apply {
                // The Compose viewport fills the stationary navigation view.
                setFrame(this@renderSnapshot.convertRect(snapshotBounds, toView = viewport))
                if (floatingBounds != null) {
                    layer.cornerRadius = snapshotBounds.useContents { size.height / 2.0 }
                    clipsToBounds = true
                }
            }
        } finally {
            if (coveringView != null && wasHidden != null) coveringView.hidden = wasHidden
        }
    }

    private val composeController = ComposeUIViewController {
        val platformInsets = LocalPlatformWindowInsets.current
        val density = LocalDensity.current
        val bottom = bottomInsetWithoutTabBar
        val screenInsets = remember(platformInsets, density, bottom) {
            if (bottom == null) platformInsets
            else ScreenWindowInsets(platformInsets, with(density) { bottom.dp.roundToPx() })
        }
        CompositionLocalProvider(
            LocalPlatformWindowInsets provides screenInsets,
            LocalNativeScreenProvidable provides true,
            LocalNativeFloatingActionButtonHost provides UIKitFloatingActionButton,
            LocalNativeNavigationBarHiddenProvidable provides (hidesNavigationBar == true),
            LocalNativeScrollHost provides proxy,
            LocalNativeBarState provides barState,
            // Back handlers of the content register with this screen's dispatcher, which routes
            // native back to them (NativeBackHandling), instead of Compose Multiplatform's.
            LocalNavigationEventDispatcherOwner provides backHandling.dispatcherOwner,
        ) {
            content()
            // Recorded after the content's effects, so NativeBarItems below registered first.
            SideEffect { bar.onComposed() }
        }
    }

    init {
        barState.listener = bar::apply
        barState.searchListener = bar::applySearch
        barState.subtitleListener = bar::applySubtitle
        barState.leadingLabelListener = bar::applyLeadingLabel
    }

    override fun loadView() {
        view = proxy.scrollView
    }

    override fun viewDidLoad() {
        super.viewDidLoad()
        addChildViewController(composeController)
        proxy.scrollView.addSubview(composeController.view)
        composeController.didMoveToParentViewController(this)
        proxy.pinnedView = composeController.view
        setContentScrollView(proxy.scrollView, forEdge = NSDirectionalRectEdgeAll)
    }

    override fun viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        updateBottomInset()
        proxy.updateInsets()
    }

    override fun viewDidDisappear(animated: Boolean) {
        super.viewDidDisappear(animated)
        keyboardInset.stop()
    }

    override fun viewWillDisappear(animated: Boolean) {
        appearance++
        super.viewWillDisappear(animated)
    }

    override fun viewWillAppear(animated: Boolean) {
        super.viewWillAppear(animated)
        val currentAppearance = ++appearance
        updateBottomInset()
        updateNavigationBarVisibility(animated)
        if (animated) {
            // UIKit이 전환 코디네이터를 설치한 뒤 표시 상태를 동기화한다.
            dispatch_async(dispatch_get_main_queue()) {
                if (appearance == currentAppearance) updateTabBarVisibility(animated = true)
            }
        } else {
            updateTabBarVisibility(animated = false)
        }
        // The appearing screen decides whether the navigation controller's toolbar is shown
        // (also when an interactive pop is cancelled and this screen appears again).
        bar.updateToolbarVisibility(animated, onlyIfTop = false)
        navigationController?.let(NativeBackSwipe::install)
        backHandling.updateBackAction()
        keyboardInset.start()
        onWillAppear()
    }
}

// 상세 화면은 전환 중에도 탭 바를 제외한 하단 여백을 사용한다.
@OptIn(InternalComposeUiApi::class)
private class ScreenWindowInsets(
    delegate: PlatformWindowInsets,
    bottom: Int,
) : PlatformWindowInsets by delegate {
    override val navigationBars = delegate.navigationBars.withBottom(bottom)
    override val systemBars = delegate.systemBars.withBottom(bottom)

    private fun PlatformInsets.withBottom(value: Int): PlatformInsets = object : PlatformInsets by this {
        override val bottom: Int = value
    }
}

/**
 * One Navigation 3 entry shown as a native screen ([controller]).
 *
 * The entry (already decorated by the host composition) is rendered here, so decorator state
 * (saveable state, ViewModel store) and its pop clean-up keep Navigation 3 semantics: the entry's
 * content leaves composition when the screen is removed, and Navigation 3 then runs `onPop`.
 */
internal class EntryScreen(
    entry: NavEntry<*>,
    leases: ContentLeases,
    private val titleImages: TitleImages = TitleImages(),
    systemTheme: State<SystemTheme>? = null,
) {

    private val state = EntryScreenState(entry, leases)

    @OptIn(InternalComposeUiApi::class)
    val controller = ComposeScreenController(
        content = {
            if (systemTheme == null) {
                state.Content()
            } else {
                CompositionLocalProvider(LocalSystemTheme provides systemTheme.value) {
                    state.Content()
                }
            }
        },
        onWillAppear = state::appear,
    )

    val contentKey: Any get() = state.contentKey

    var entry: NavEntry<*>
        get() = state.entry
        set(value) {
            state.entry = value
            applyChrome()
        }

    /** One of [NativeTabs]' shared screens: it hides the tab bar whatever its metadata says. */
    var shared: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyChrome()
        }

    init {
        applyChrome()
    }

    /** Removed from the native stack for good: drop the content so Navigation 3 can clean up. */
    fun markRemoved() {
        state.remove()
    }

    private fun applyChrome() {
        val entry = state.entry
        controller.bar.baseTitle = entry.nativeTitle
        controller.bar.initialTrailing = entry.nativeInitialTrailing
        controller.bar.titleImage = titleImages[state.contentKey]
        controller.navigationItem.largeTitleDisplayMode = if (entry.nativeLargeTitle) {
            UINavigationItemLargeTitleDisplayMode.UINavigationItemLargeTitleDisplayModeAlways
        } else {
            UINavigationItemLargeTitleDisplayMode.UINavigationItemLargeTitleDisplayModeNever
        }
        controller.hidesTabBar = shared || entry.nativeHidesTabBar
    }
}

private class EntryScreenState(initialEntry: NavEntry<*>, private val leases: ContentLeases) {
    val id: Long = nextScreenId++
    val contentKey: Any = initialEntry.contentKey
    var entry: NavEntry<*> by mutableStateOf(initialEntry)
    private var removed by mutableStateOf(false)

    fun appear() {
        if (!removed) leases.acquire(contentKey, id)
    }

    fun remove() {
        removed = true
        leases.forget(contentKey, id)
    }

    @Composable
    fun Content() {
        if (removed || !leases.canCompose(contentKey, id)) return
        val current = entry
        DisposableEffect(contentKey) {
            leases.hold(contentKey, id)
            onDispose { leases.release(contentKey, id) }
        }
        current.Content()
    }

    private companion object {
        var nextScreenId = 0L
    }
}
