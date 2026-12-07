package dev.hyperears.hook

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import dev.hyperears.R
import dev.hyperears.bridge.ModuleContract
import dev.hyperears.integration.ControlRequest
import dev.hyperears.integration.EarbudState
import dev.hyperears.integration.MiLinkCardPresentationId
import dev.hyperears.integration.NoiseMode
import dev.hyperears.integration.NiceHckYuanDaoOrigAdapter
import dev.hyperears.integration.StandardControlRequest
import dev.hyperears.integration.YuanDaoAncLevel
import dev.hyperears.integration.YuanDaoAncLevelFeatureState
import dev.hyperears.integration.YuanDaoControlRequest
import java.lang.ref.WeakReference

/**
 * Four-mode + depth-tier presentation for the YuanDao OriG in.
 *
 * The vendor app exposes off / transparency / wind / ANC as sibling modes and the ANC depth as a
 * separate "选项" row. MiLink's stock card only carries three modes, so this adapter repurposes the
 * native mode slot with four cloned native items.
 *
 * The depth tier rides in the ANC section header instead of a second row: this card's container
 * has a bounded height, so an extra row pushes the footer out of the rounded card. Three compact
 * chips sit at the trailing edge of the "降噪控制" header, visible only while ANC is current.
 * Everything is restored on unbind; if the header cannot be wrapped the card keeps the four-mode
 * surface without depth selection instead of failing the section.
 *
 * Depth is a wire mode (`0x02` / `0x03` / `0x10`), not a separate byte, so selecting a tier is a
 * [YuanDaoControlRequest.SetAncLevel] and the reported mode decides which tier is current.
 */
internal object YuanDaoFourModeMiLinkCardAdapter : MiLinkCardAdapter {
    override val presentationId: MiLinkCardPresentationId = NiceHckYuanDaoOrigAdapter.PRESENTATION_ID

    override val nativeSurface: MiLinkNativeCardSurface = MiLinkNativeCardSurface.ANC_THREE_STATE

    override fun nativeSurfaceNoiseMode(state: EarbudState): NoiseMode? = state.noiseMode

    override fun bind(
        root: View,
        address: String,
        environment: MiLinkCardEnvironment,
    ): MiLinkCardBinding? {
        val row = NativeAncModeRow.resolve(root) ?: return skipped(address, "native-anc-row-unavailable")
        val host = NativeHost(root, row)
        val items = MODE_ORDER.map { mode ->
            val source = row.items[SOURCE_INDEX.getValue(mode)]
            host.createItem(source, MODE_LABELS.getValue(mode))
                ?: return skipped(address, "mode-item-construction-failed")
        }
        if (!host.installModes(items, SECTION_LABEL)) {
            return skipped(address, "native-container-detached")
        }

        val chips = buildLevelChips(root.context)
        if (!host.installLevelChips(chips)) {
            host.restore()
            return skipped(address, "level-chips-unavailable")
        }

        val binding = Binding(host, items, address, environment)
        items.forEachIndexed { index, item ->
            item.setOnClickListener { binding.onModeClicked(MODE_ORDER[index]) }
        }
        host.bindLevelClicks(binding::onLevelClicked)
        ModuleLog.debug(
            COMPONENT,
            "bound YuanDao four-mode card layout=${row.layout.logName} " +
                "address=${maskBluetoothAddress(address)}",
        )
        return binding
    }

    private fun skipped(address: String, reason: String): MiLinkCardBinding? {
        ModuleLog.debug(
            COMPONENT,
            "skipped YuanDao four-mode card reason=$reason address=${maskBluetoothAddress(address)}",
        )
        return null
    }

    private class Binding(
        private val host: NativeHost,
        items: List<View>,
        private val address: String,
        private val environment: MiLinkCardEnvironment,
    ) : MiLinkCardBinding {
        private val items = items.map(::WeakReference)
        private var lastRendered: YuanDaoFourModeCardPolicy.CardState? = null

        override fun render(state: EarbudState) {
            val views = items.mapNotNull(WeakReference<View>::get)
            if (views.size != this.items.size) return
            val projected = YuanDaoFourModeCardPolicy.render(state)
            views.forEachIndexed { index, view ->
                view.setNativeChoiceEnabled(projected.enabled)
                view.setSelectedTree(MODE_ORDER[index] == projected.mode)
            }
            host.renderLevelChips(projected)
            if (lastRendered != projected) {
                lastRendered = projected
                ModuleLog.debug(
                    COMPONENT,
                    "rendered YuanDao four-mode card mode=${projected.mode} level=${projected.level} " +
                        "levelVisible=${projected.depthVisible} " +
                        "address=${maskBluetoothAddress(address)}",
                )
            }
        }

        fun onModeClicked(mode: NoiseMode) {
            val current = environment.stateProvider(address)
            val request = YuanDaoFourModeCardPolicy.modeRequest(current, mode) ?: return
            environment.controlSender(address, request)
        }

        fun onLevelClicked(level: YuanDaoAncLevel) {
            val current = environment.stateProvider(address)
            val request = YuanDaoFourModeCardPolicy.levelRequest(current, level) ?: return
            environment.controlSender(address, request)
        }

        override fun unbind() {
            items.mapNotNull(WeakReference<View>::get).forEach { it.setOnClickListener(null) }
            host.restore()
        }
    }

    private class NativeHost(
        private val root: View,
        private val row: NativeAncModeRow,
    ) {
        private data class Original(
            val view: View,
            val index: Int,
            val layoutParams: ViewGroup.LayoutParams,
            val visibility: Int,
        )

        private val container: LinearLayout = row.container
        private val title: TextView? = root.findMiLinkView(row.layout.titleId) as? TextView
        private val originalTitle: CharSequence? = title?.text
        private val originals = row.items.map { item ->
            Original(
                view = item,
                index = container.indexOfChild(item),
                layoutParams = item.layoutParams,
                visibility = item.visibility,
            )
        }
        private val added = mutableListOf<WeakReference<View>>()
        private val levelChips = mutableListOf<LevelChip>()
        private var levelGroup: LinearLayout? = null
        private var levelWrapper: FrameLayout? = null
        private var levelParent = WeakReference<ViewGroup>(null)
        private var levelTitleParams: ViewGroup.LayoutParams? = null
        private var levelTitleIndex = -1
        private var levelVisible = false

        fun createItem(source: View, label: String): View? =
            row.layout.createItem(root, source, label)

        fun installModes(items: List<View>, titleText: String): Boolean {
            if (container.parent == null) return false
            title?.text = titleText
            originals.sortedByDescending(Original::index).forEach { original ->
                if (original.view.parent === container) container.removeView(original.view)
            }
            val insertion = originals.minOfOrNull(Original::index)
                ?.coerceIn(0, container.childCount)
                ?: container.childCount
            items.forEachIndexed { offset, item ->
                container.addView(item, insertion + offset)
                added += WeakReference(item)
            }
            return true
        }

        /**
         * Wraps the section title so the tier chips can share its row. A new row is not an option:
         * the card container is height-bounded and a fifth row pushes the footer past the rounded
         * background, which clips it.
         */
        fun installLevelChips(chips: List<LevelChip>): Boolean {
            val titleView = title ?: return false
            val parent = titleView.parent as? ViewGroup ?: return false
            val index = parent.indexOfChild(titleView).takeIf { it >= 0 } ?: return false
            val params = titleView.layoutParams

            val group = LinearLayout(root.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
            }
            chips.forEachIndexed { position, chip ->
                val chipParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                if (position > 0) chipParams.marginStart = root.context.dp(CHIP_GAP_DP)
                group.addView(chip.view, chipParams)
            }

            val wrapper = FrameLayout(root.context).apply {
                layoutParams = params.copyWithHeight(ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            parent.removeViewAt(index)
            // Keep the caption at its natural width so it never runs underneath the chips.
            titleView.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            )
            wrapper.addView(titleView)
            wrapper.addView(
                group,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.END or Gravity.CENTER_VERTICAL,
                ),
            )
            parent.addView(wrapper, index)

            levelWrapper = wrapper
            levelGroup = group
            levelParent = WeakReference(parent)
            levelTitleParams = params
            levelTitleIndex = index
            levelChips += chips
            return true
        }

        fun bindLevelClicks(listener: (YuanDaoAncLevel) -> Unit) {
            levelChips.forEach { chip ->
                chip.view.setOnClickListener { listener(chip.level) }
            }
        }

        fun renderLevelChips(state: YuanDaoFourModeCardPolicy.CardState) {
            if (levelGroup == null) return
            setLevelVisible(state.depthVisible)
            levelChips.forEach { chip ->
                val selected = state.depthEnabled && chip.level == state.level
                val enabled = state.depthEnabled && chip.level in state.supportedLevels
                chip.update(selected = selected, enabled = enabled)
            }
        }

        /** Fades the tier chips in only while ANC is current; the header reverts otherwise. */
        private fun setLevelVisible(visible: Boolean) {
            if (levelVisible == visible) return
            levelVisible = visible
            val group = levelGroup ?: return
            group.animate().cancel()
            if (!visible) {
                group.visibility = View.GONE
                group.alpha = 1f
                return
            }
            if (!group.isAttachedToWindow) {
                group.alpha = 1f
                group.visibility = View.VISIBLE
                return
            }
            group.alpha = 0f
            group.visibility = View.VISIBLE
            group.animate().alpha(1f).setDuration(REVEAL_DURATION_MS).start()
        }

        fun restore() {
            levelChips.forEach { chip -> chip.view.setOnClickListener(null) }
            levelChips.clear()
            levelGroup?.let { group ->
                group.animate().cancel()
                (group.parent as? ViewGroup)?.removeView(group)
            }
            levelGroup = null
            levelWrapper?.let { wrapper ->
                val titleView = title
                if (titleView != null) (titleView.parent as? ViewGroup)?.removeView(titleView)
                (wrapper.parent as? ViewGroup)?.removeView(wrapper)
                val parent = levelParent.get()
                val params = levelTitleParams
                if (titleView != null && parent != null && params != null) {
                    titleView.layoutParams = params
                    parent.addView(titleView, levelTitleIndex.coerceAtMost(parent.childCount))
                }
            }
            levelWrapper = null
            levelParent = WeakReference(null)
            levelTitleParams = null
            levelTitleIndex = -1
            levelVisible = false

            added.mapNotNull(WeakReference<View>::get).forEach { view ->
                (view.parent as? ViewGroup)?.removeView(view)
            }
            added.clear()
            originals.sortedBy(Original::index).forEach { original ->
                if (original.view.parent == null) {
                    original.view.layoutParams = original.layoutParams
                    original.view.visibility = original.visibility
                    container.addView(
                        original.view,
                        original.index.coerceIn(0, container.childCount),
                    )
                }
            }
            title?.text = originalTitle
        }
    }

    /** One compact tier chip: tier artwork plus a two-or-three character label. */
    private class LevelChip(
        val level: YuanDaoAncLevel,
        val view: LinearLayout,
        private val accent: Int,
    ) {
        private var selected: Boolean? = null

        fun update(selected: Boolean, enabled: Boolean) {
            view.setSelectedTree(selected)
            view.isEnabled = enabled
            view.isClickable = enabled
            view.alpha = if (enabled) ENABLED_ALPHA else DISABLED_ALPHA
            if (this.selected != selected) {
                this.selected = selected
                view.background = GradientDrawable().apply {
                    cornerRadius = CHIP_CORNER_RADIUS_PX
                    setColor(
                        if (selected) {
                            (accent and 0x00FFFFFF) or (CHIP_SELECTED_ALPHA shl 24)
                        } else {
                            Color.TRANSPARENT
                        },
                    )
                }
            }
        }
    }

    private fun buildLevelChips(context: Context): List<LevelChip> {
        val tint = depthIconTint(context)
        val accent = context.themeColor(android.R.attr.colorControlActivated, FALLBACK_ACCENT)
        return DEPTH_ORDER.map { level ->
            val chip = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                minimumHeight = context.dp(CHIP_MIN_HEIGHT_DP)
                setPadding(
                    context.dp(CHIP_PADDING_H_DP),
                    0,
                    context.dp(CHIP_PADDING_H_DP),
                    0,
                )
            }
            val icon = ImageView(context).apply {
                setImageDrawable(depthIconDrawable(context, level))
                imageTintList = tint
                layoutParams = LinearLayout.LayoutParams(
                    context.dp(CHIP_ICON_DP),
                    context.dp(CHIP_ICON_DP),
                )
            }
            val label = TextView(context).apply {
                text = LEVEL_LABELS.getValue(level)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, CHIP_TEXT_SP)
                setTextColor(tint)
                maxLines = 1
                includeFontPadding = false
                setPadding(context.dp(CHIP_LABEL_GAP_DP), 0, 0, 0)
            }
            chip.addView(icon)
            chip.addView(label)
            LevelChip(level, chip, accent)
        }
    }

    private fun View.setNativeChoiceEnabled(enabled: Boolean) {
        isEnabled = enabled
        isClickable = enabled
        alpha = if (enabled) ENABLED_ALPHA else DISABLED_ALPHA
    }

    private fun View.setSelectedTree(selected: Boolean) {
        isSelected = selected
        if (this !is ViewGroup) return
        for (index in 0 until childCount) getChildAt(index).setSelectedTree(selected)
    }

    /** Loads tier artwork from the module APK; the host only ships one shared ANC icon. */
    private fun depthIconDrawable(context: Context, level: YuanDaoAncLevel): Drawable? = runCatching {
        val resources = context.packageManager
            .getResourcesForApplication(ModuleContract.MODULE_PACKAGE)
        ResourcesCompat.getDrawable(resources, LEVEL_ICONS.getValue(level), null)?.mutate()
    }.onFailure {
        ModuleLog.warn(COMPONENT, "YuanDao depth icon unavailable", it)
    }.getOrNull()

    /** Follows the card's selected accent so the chips match the native modes. */
    private fun depthIconTint(context: Context): ColorStateList {
        val accent = context.themeColor(android.R.attr.colorControlActivated, FALLBACK_ACCENT)
        val idle = context.themeColor(android.R.attr.textColorSecondary, FALLBACK_IDLE)
        return ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
            intArrayOf(accent, idle),
        )
    }

    private fun Context.themeColor(attr: Int, fallback: Int): Int {
        val values = obtainStyledAttributes(intArrayOf(attr))
        return try {
            values.getColor(0, fallback)
        } finally {
            values.recycle()
        }
    }

    private fun Context.dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun ViewGroup.LayoutParams.copyWithHeight(height: Int): ViewGroup.LayoutParams =
        when (this) {
            is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(this).also { it.height = height }
            is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(this).also { it.height = height }
            else -> ViewGroup.LayoutParams(this.width, height)
        }

    private const val COMPONENT = "MiLinkUi"
    private const val SECTION_LABEL = "降噪控制"
    private const val ENABLED_ALPHA = 1.0f
    private const val DISABLED_ALPHA = 0.45f
    private const val REVEAL_DURATION_MS = 160L
    private const val CHIP_GAP_DP = 6
    private const val CHIP_PADDING_H_DP = 8
    private const val CHIP_MIN_HEIGHT_DP = 24
    private const val CHIP_ICON_DP = 13
    private const val CHIP_LABEL_GAP_DP = 3
    private const val CHIP_TEXT_SP = 11f
    private const val CHIP_SELECTED_ALPHA = 0x26
    private const val CHIP_CORNER_RADIUS_PX = 999f
    private val FALLBACK_ACCENT = 0xFF3482FF.toInt()
    private val FALLBACK_IDLE = 0xFF8A8A8E.toInt()

    private val MODE_ORDER = listOf(
        NoiseMode.OFF,
        NoiseMode.TRANSPARENCY,
        NoiseMode.WIND,
        NoiseMode.ANC,
    )
    private val MODE_LABELS = mapOf(
        NoiseMode.OFF to "关闭",
        NoiseMode.TRANSPARENCY to "通透",
        NoiseMode.WIND to "风噪",
        NoiseMode.ANC to "降噪",
    )

    /** Stock order is transparency, ANC, off; WIND borrows the ANC artwork. */
    private val SOURCE_INDEX = mapOf(
        NoiseMode.OFF to 2,
        NoiseMode.TRANSPARENCY to 0,
        NoiseMode.WIND to 1,
        NoiseMode.ANC to 1,
    )

    private val DEPTH_ORDER = listOf(
        YuanDaoAncLevel.NORMAL,
        YuanDaoAncLevel.DEEP,
        YuanDaoAncLevel.EXPERIMENTAL,
    )
    private val LEVEL_LABELS = mapOf(
        YuanDaoAncLevel.NORMAL to "普通",
        YuanDaoAncLevel.DEEP to "深度",
        YuanDaoAncLevel.EXPERIMENTAL to "实验性",
    )
    private val LEVEL_ICONS = mapOf(
        YuanDaoAncLevel.NORMAL to R.drawable.ic_yuandao_anc_normal,
        YuanDaoAncLevel.DEEP to R.drawable.ic_yuandao_anc_deep,
        YuanDaoAncLevel.EXPERIMENTAL to R.drawable.ic_yuandao_anc_experimental,
    )
}

/** Pure projection and request policy, so the card contains no independent mode state. */
internal object YuanDaoFourModeCardPolicy {
    data class CardState(
        val mode: NoiseMode,
        val level: YuanDaoAncLevel?,
        val enabled: Boolean,
        val depthEnabled: Boolean,
        val depthVisible: Boolean,
        val supportedLevels: Set<YuanDaoAncLevel>,
    )

    fun render(state: EarbudState): CardState {
        val feature = state.features.get<YuanDaoAncLevelFeatureState>()
        val active = state.sessionActive && state.connected
        val mode = state.noiseMode ?: NoiseMode.OFF
        val ancActive = active && mode == NoiseMode.ANC
        return CardState(
            mode = mode,
            level = feature?.current,
            enabled = active,
            depthEnabled = ancActive,
            depthVisible = ancActive,
            supportedLevels = feature?.supported.orEmpty(),
        )
    }

    /** "降噪" resumes the reported tier, defaulting to the vendor app's 普通 on first entry. */
    fun modeRequest(state: EarbudState, mode: NoiseMode): ControlRequest? {
        if (!render(state).enabled) return null
        if (mode != NoiseMode.ANC) return StandardControlRequest.SetNoiseMode(mode)
        val current = render(state)
        val level = current.level ?: YuanDaoAncLevel.NORMAL
        if (current.mode == NoiseMode.ANC && current.level == level) return null
        return YuanDaoControlRequest.SetAncLevel(level)
    }

    fun levelRequest(state: EarbudState, level: YuanDaoAncLevel): ControlRequest? {
        val current = render(state)
        if (!current.depthEnabled) return null
        if (level !in current.supportedLevels) return null
        if (current.level == level) return null
        return YuanDaoControlRequest.SetAncLevel(level)
    }
}
