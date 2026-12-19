/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.home

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.activity.OnBackPressedCallback
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentTransaction
import androidx.fragment.app.commit
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.MutableLiveData
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import com.lightning.files.R
import com.lightning.files.databinding.MainFragmentBinding
import com.lightning.files.filelist.FileListFragment
import com.lightning.files.navigation.NavigationFragment
import com.lightning.files.settings.Settings
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.dpToDimension
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.getDimensionPixelSizeByAttr
import com.lightning.files.util.putArgs
import com.lightning.files.util.valueCompat

class MainFragment :
    Fragment(),
    HomeFragment.Host,
    FileListFragment.Host,
    NavigationFragment.Listener {

    private val args by args<Args>()

    private lateinit var binding: MainFragmentBinding
    private lateinit var navigationFragment: NavigationFragment

    private var currentTabId: Int = R.id.nav_home
    private var returnTabId: Int? = null
    private var returnEntryPath: Path? = null
    private var isBrowseActionModeActive: Boolean = false
    private var isUpdatingBottomNavSelection: Boolean = false
    private var isFrostedGlassEnabled: Boolean = false
    private var isCapturingBackdrop: Boolean = false
    private var frostedBitmap: Bitmap? = null
    private var frostedCanvas: Canvas? = null
    private val frostedPreDrawListener = ViewTreeObserver.OnPreDrawListener {
        updateFrostedBackdrop()
        true
    }
    private var pendingBrowsePath: Path? = null
    private var pendingExpandSearch: Boolean = false
    private val browseCurrentPathLiveData = MutableLiveData<Path>()

    private val homeFragment: HomeFragment?
        get() = childFragmentManager.findFragmentByTag(TAG_HOME) as? HomeFragment

    private val browseFragment: FileListFragment?
        get() = childFragmentManager.findFragmentByTag(TAG_BROWSE) as? FileListFragment

    private val favoritesFragment: FavoritesFragment?
        get() = childFragmentManager.findFragmentByTag(TAG_FAVORITES) as? FavoritesFragment

    val currentBrowsePathOrNull: Path?
        get() = browseFragment?.currentPathOrNull

    private val backPressedCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                binding.drawerLayout.closeDrawer(GravityCompat.START)
                return
            }
            if (currentTabId == R.id.nav_browse) {
                if (browseFragment?.handleBackPressed(returnEntryPath) == true) {
                    return
                }
                val targetReturnTab = returnTabId
                if (targetReturnTab != null) {
                    returnTabId = null
                    returnEntryPath = null
                    selectTab(targetReturnTab)
                    return
                }
            }
            if (currentTabId != R.id.nav_home) {
                selectTab(R.id.nav_home)
                return
            }
            isEnabled = false
            requireActivity().onBackPressedDispatcher.onBackPressed()
            isEnabled = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        currentTabId = savedInstanceState?.getInt(STATE_CURRENT_TAB_ID, args.initialTabId)
            ?: args.initialTabId
        if (currentTabId != R.id.nav_home && currentTabId != R.id.nav_browse &&
            currentTabId != R.id.nav_favorites) {
            currentTabId = R.id.nav_home
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        MainFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        if (savedInstanceState == null) {
            navigationFragment = NavigationFragment()
            val home = HomeFragment()
            val browse = FileListFragment().putArgs(
                FileListFragment.Args(args.intent, isMainTabBrowse = true)
            )
            childFragmentManager.commit {
                add(R.id.navigationFragment, navigationFragment)
                add(R.id.fragmentContainer, home, TAG_HOME)
                add(R.id.fragmentContainer, browse, TAG_BROWSE)
                when (currentTabId) {
                    R.id.nav_browse -> {
                        hide(home)
                        show(browse)
                    }
                    else -> {
                        show(home)
                        hide(browse)
                    }
                }
            }
        } else {
            navigationFragment = childFragmentManager.findFragmentById(R.id.navigationFragment)
                as NavigationFragment
        }
        navigationFragment.listener = this

        val pillInitialBottomMargin =
            (binding.bottomNavPillCard.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        if (resources.configuration.smallestScreenWidthDp >= 600) {
            binding.bottomNavPillCard.updateLayoutParams<android.widget.FrameLayout.LayoutParams> {
                width = requireContext().dpToDimensionPixelSize(460)
                gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            }
        }
        val pillMarginGap = requireContext().dpToDimensionPixelSize(12)
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNavPillCard) { view, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = pillInitialBottomMargin + sysBars.bottom
            }
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNavigation) { view, insets ->
            view.updatePadding(bottom = 0)
            insets
        }
        binding.bottomNavPillCard.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop) && binding.bottomNavPillCard.isVisible) {
                ViewCompat.requestApplyInsets(binding.fragmentContainer)
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.fragmentContainer) { _, insets ->
            if (!binding.bottomNavPillCard.isVisible) {
                return@setOnApplyWindowInsetsListener insets
            }
            val pillHeight = binding.bottomNavPillCard.height
                .takeIf { it > 0 }
                ?: requireContext().dpToDimensionPixelSize(64)
            val extraBottom = pillHeight + pillInitialBottomMargin + pillMarginGap
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val tappable = insets.getInsets(WindowInsetsCompat.Type.tappableElement())
            val gestures = insets.getInsets(WindowInsetsCompat.Type.systemGestures())
            val mandatoryGestures =
                insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())
            WindowInsetsCompat.Builder(insets)
                .setInsets(
                    WindowInsetsCompat.Type.systemBars(),
                    Insets.of(sysBars.left, sysBars.top, sysBars.right, sysBars.bottom + extraBottom)
                )
                .setInsets(
                    WindowInsetsCompat.Type.tappableElement(),
                    Insets.of(tappable.left, tappable.top, tappable.right, tappable.bottom + extraBottom)
                )
                .setInsets(
                    WindowInsetsCompat.Type.systemGestures(),
                    Insets.of(gestures.left, gestures.top, gestures.right, gestures.bottom + extraBottom)
                )
                .setInsets(
                    WindowInsetsCompat.Type.mandatorySystemGestures(),
                    Insets.of(
                        mandatoryGestures.left,
                        mandatoryGestures.top,
                        mandatoryGestures.right,
                        mandatoryGestures.bottom + extraBottom
                    )
                )
                .build()
        }

        isUpdatingBottomNavSelection = true
        binding.bottomNavigation.selectedItemId = currentTabId
        isUpdatingBottomNavSelection = false

        binding.bottomNavigation.setOnItemSelectedListener { item ->
            if (isUpdatingBottomNavSelection) {
                return@setOnItemSelectedListener true
            }
            switchToTab(item.itemId)
            true
        }

        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            backPressedCallback
        )

        Settings.BOTTOM_PILL_FROSTED_GLASS.observe(viewLifecycleOwner) { frosted ->
            applyBottomPillStyle(frosted == true)
        }

        if (savedInstanceState == null && currentTabId != R.id.nav_home &&
            currentTabId != R.id.nav_browse) {
            switchToTab(currentTabId)
        }
    }

    override fun onDestroyView() {
        binding.fragmentContainer.viewTreeObserver.removeOnPreDrawListener(frostedPreDrawListener)
        frostedBitmap?.recycle()
        frostedBitmap = null
        frostedCanvas = null
        super.onDestroyView()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putInt(STATE_CURRENT_TAB_ID, currentTabId)
    }

    private fun selectTab(tabId: Int) {
        if (currentTabId == tabId) {
            return
        }
        isUpdatingBottomNavSelection = true
        binding.bottomNavigation.selectedItemId = tabId
        isUpdatingBottomNavSelection = false
        switchToTab(tabId)
    }

    private fun switchToTab(tabId: Int) {
        currentTabId = tabId
        updateBottomNavigationVisibility()

        val home = homeFragment
        val browse = browseFragment
        var favorites = favoritesFragment

        childFragmentManager.commit {
            setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
            home?.let { if (tabId == R.id.nav_home) show(it) else hide(it) } ?: run {
                if (tabId == R.id.nav_home) {
                    add(R.id.fragmentContainer, HomeFragment(), TAG_HOME)
                }
            }
            browse?.let { if (tabId == R.id.nav_browse) show(it) else hide(it) } ?: run {
                if (tabId != R.id.nav_browse) {
            returnTabId = null
            returnEntryPath = null
            val ctx = context
            if (ctx != null && browse != null &&
                PrivateFolderManager.isPrivateFolder(ctx, browse.currentPathOrNull)
            ) {
                browse.navigateToRootFromHost(Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat)
            }
        }
        if (tabId == R.id.nav_browse) {
                    val created = FileListFragment().putArgs(
                        FileListFragment.Args(args.intent, isMainTabBrowse = true)
                    )
                    add(R.id.fragmentContainer, created, TAG_BROWSE)
                }
            }
            if (tabId == R.id.nav_favorites) {
                val targetFavorites = favorites ?: FavoritesFragment().also {
                    favorites = it
                    add(R.id.fragmentContainer, it, TAG_FAVORITES)
                }
                show(targetFavorites)
            } else {
                favorites?.let { hide(it) }
            }
        }

        if (tabId != R.id.nav_browse) {
            returnTabId = null
            returnEntryPath = null
            val ctx = context
            if (ctx != null && browse != null &&
                PrivateFolderManager.isPrivateFolder(ctx, browse.currentPathOrNull)
            ) {
                browse.navigateToRootFromHost(Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat)
            }
        }
        if (tabId == R.id.nav_browse) {
            pendingBrowsePath?.let { path ->
                pendingBrowsePath = null
                browseFragment?.navigateToFromHost(path)
            }
            if (pendingExpandSearch) {
                pendingExpandSearch = false
                browseFragment?.expandSearchFromHost()
            }
        }
    }

    private fun applyBottomPillStyle(frosted: Boolean) {
        isFrostedGlassEnabled = frosted
        val context = requireContext()
        val card = binding.bottomNavPillCard
        val backdrop = binding.bottomNavFrostedBackdrop
        val observer = binding.fragmentContainer.viewTreeObserver
        observer.removeOnPreDrawListener(frostedPreDrawListener)

        if (frosted) {
            val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val surfaceLow =
                context.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainerLow)
            val surfaceHigh =
                context.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainerHigh)
            val primary = context.getColorByAttr(androidx.appcompat.R.attr.colorPrimary)
            val primaryContainer =
                context.getColorByAttr(com.google.android.material.R.attr.colorPrimaryContainer)

            val baseGlass = ColorUtils.blendARGB(surfaceLow, surfaceHigh, 0.35f)
            val glassTint = if (isNight) {
                ColorUtils.setAlphaComponent(baseGlass, 196)
            } else {
                ColorUtils.setAlphaComponent(
                    ColorUtils.blendARGB(baseGlass, Color.WHITE, 0.35f),
                    206
                )
            }
            backdrop.isVisible = true
            backdrop.setColorFilter(glassTint, PorterDuff.Mode.SRC_OVER)
            backdrop.foreground = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    ColorUtils.setAlphaComponent(Color.WHITE, if (isNight) 22 else 72),
                    Color.TRANSPARENT
                )
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                backdrop.setRenderEffect(
                    RenderEffect.createBlurEffect(36f, 36f, Shader.TileMode.CLAMP)
                )
            }
            card.setCardBackgroundColor(ColorStateList.valueOf(Color.TRANSPARENT))
            card.strokeColor = if (isNight) {
                ColorUtils.setAlphaComponent(Color.WHITE, 46)
            } else {
                ColorUtils.setAlphaComponent(Color.WHITE, 190)
            }
            card.strokeWidth = context.dpToDimensionPixelSize(1)
            card.cardElevation = context.dpToDimension(10)

            val indicatorColor = if (isNight) {
                ColorUtils.setAlphaComponent(
                    ColorUtils.blendARGB(primaryContainer, primary, 0.18f),
                    195
                )
            } else {
                ColorUtils.setAlphaComponent(
                    ColorUtils.blendARGB(primaryContainer, Color.WHITE, 0.28f),
                    215
                )
            }
            binding.bottomNavigation.itemActiveIndicatorColor =
                ColorStateList.valueOf(indicatorColor)

            observer.addOnPreDrawListener(frostedPreDrawListener)
            card.post { updateFrostedBackdrop() }
        } else {
            backdrop.isVisible = false
            backdrop.setImageBitmap(null)
            backdrop.foreground = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                backdrop.setRenderEffect(null)
            }
            val surfaceLow =
                context.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainerLow)
            val primaryContainer =
                context.getColorByAttr(com.google.android.material.R.attr.colorPrimaryContainer)
            card.setCardBackgroundColor(ColorStateList.valueOf(surfaceLow))
            card.strokeColor = context.getColorByAttr(R.attr.colorCardStroke)
            card.strokeWidth = context.getDimensionPixelSizeByAttr(R.attr.cardStrokeWidth)
            card.cardElevation = context.dpToDimension(6)
            binding.bottomNavigation.itemActiveIndicatorColor =
                ColorStateList.valueOf(primaryContainer)
        }
    }

    private fun updateFrostedBackdrop() {
        if (!isFrostedGlassEnabled || isCapturingBackdrop || !isAdded) return
        val card = binding.bottomNavPillCard
        val content = binding.fragmentContainer
        if (!card.isVisible || card.width <= 0 || card.height <= 0 ||
            content.width <= 0 || content.height <= 0
        ) {
            return
        }
        val scale = 0.14f
        val targetWidth = (card.width * scale).toInt().coerceAtLeast(1)
        val targetHeight = (card.height * scale).toInt().coerceAtLeast(1)
        val bitmap = frostedBitmap?.takeIf {
            !it.isRecycled && it.width == targetWidth && it.height == targetHeight
        } ?: Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888).also {
            frostedBitmap?.recycle()
            frostedBitmap = it
            frostedCanvas = Canvas(it)
        }
        val canvas = frostedCanvas ?: return
        isCapturingBackdrop = true
        try {
            val surfaceColor =
                requireContext().getColorByAttr(com.google.android.material.R.attr.colorSurface)
            canvas.drawColor(surfaceColor)
            canvas.save()
            canvas.scale(scale, scale)
            canvas.translate(-card.x, -card.y)
            runCatching { content.draw(canvas) }
            canvas.restore()
            binding.bottomNavFrostedBackdrop.setImageBitmap(bitmap)
        } finally {
            isCapturingBackdrop = false
        }
    }

    private fun updateBottomNavigationVisibility() {
        val shouldBeVisible = !(currentTabId == R.id.nav_browse && isBrowseActionModeActive)
        if (binding.bottomNavPillCard.isVisible != shouldBeVisible) {
            binding.bottomNavPillCard.isVisible = shouldBeVisible
            ViewCompat.requestApplyInsets(binding.fragmentContainer)
        }
    }

    fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (currentTabId == R.id.nav_browse) {
            return browseFragment?.onKeyShortcut(keyCode, event) == true
        }
        return false
    }

    // HomeFragment.Host

    override fun openDrawer() {
        binding.drawerLayout.openDrawer(GravityCompat.START)
    }

    override fun openBrowseAt(path: Path, expandSearch: Boolean) {
        if (currentTabId != R.id.nav_browse) {
            returnTabId = currentTabId
            returnEntryPath = path
        }
        val browse = browseFragment
        if (browse != null && browse.isAdded && browse.context != null) {
            selectTab(R.id.nav_browse)
            browse.navigateToFromHost(path)
            if (expandSearch) {
                browse.expandSearchFromHost()
            }
        } else {
            pendingBrowsePath = path
            pendingExpandSearch = expandSearch
            selectTab(R.id.nav_browse)
        }
    }

    override fun openDualPanel(path: Path?) {
        val targetPath = path ?: currentBrowsePathOrNull
            ?: Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat
        (activity as? FileListFragment.Host)?.onEnterDualPaneRequested(targetPath)
    }

    // FileListFragment.Host

    override fun onPaneActivated(paneIndex: Int) {}

    override fun onPanePathChanged(paneIndex: Int, path: Path) {
        browseCurrentPathLiveData.value = path
    }

    override fun onActionModeVisibilityChanged(isActive: Boolean) {
        isBrowseActionModeActive = isActive
        if (this::binding.isInitialized) {
            updateBottomNavigationVisibility()
        }
    }

    override fun openNavigationDrawer() {
        binding.drawerLayout.openDrawer(GravityCompat.START)
    }

    override fun getOtherPanePath(paneIndex: Int): Path? = null

    override fun onEnterDualPaneRequested(currentPath: Path) {
        (activity as? FileListFragment.Host)?.onEnterDualPaneRequested(currentPath)
    }

    override fun onStorageAccessGranted() {
        homeFragment?.refreshFromHost()
    }

    // NavigationFragment.Listener

    override val currentPath: Path
        get() = browseCurrentPathLiveData.value
            ?: currentBrowsePathOrNull
            ?: Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat

    override fun navigateTo(path: Path) {
        selectTab(R.id.nav_browse)
        browseFragment?.navigateToFromHost(path)
    }

    override fun navigateToRoot(path: Path) {
        selectTab(R.id.nav_browse)
        browseFragment?.navigateToRootFromHost(path)
    }

    override fun navigateToDefaultRoot() {
        navigateToRoot(Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat)
    }

    override fun observeCurrentPath(owner: LifecycleOwner, observer: (Path) -> Unit) {
        browseCurrentPathLiveData.observe(owner, observer)
    }

    override fun closeNavigationDrawer() {
        binding.drawerLayout.closeDrawer(GravityCompat.START)
    }

    @Parcelize
    class Args(
        val intent: Intent,
        val initialTabId: Int = R.id.nav_home
    ) : ParcelableArgs

    companion object {
        private const val TAG_HOME = "home"
        private const val TAG_BROWSE = "browse"
        private const val TAG_FAVORITES = "favorites"
        private const val STATE_CURRENT_TAB_ID = "current_tab_id"
    }
}
