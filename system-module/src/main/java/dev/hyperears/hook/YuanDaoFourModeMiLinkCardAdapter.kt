package dev.hyperears.hook

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.hyperears.integration.ControlRequest
import dev.hyperears.integration.EarbudState
import dev.hyperears.integration.MiLinkCardPresentationId
import dev.hyperears.integration.NiceHckYuanDaoOrigAdapter
import dev.hyperears.integration.NoiseMode
import dev.hyperears.integration.StandardControlRequest
import dev.hyperears.integration.YuanDaoAncLevel
import dev.hyperears.integration.YuanDaoAncLevelFeatureState
import dev.hyperears.integration.YuanDaoControlRequest
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * Four-mode + depth-tier presentation for the YuanDao OriG in.
 *
 * The vendor app exposes off / transparency / wind / ANC as sibling modes and the ANC depth as a
 * separate "选项" row. MiLink's stock card only carries three modes, so this adapter repurposes the
 * native mode slot with four cloned native items.
 *
 * The depth tier rides in the ANC section header instead of a second row: this card's container has
 * a bounded height, so an extra row pushes the footer out of the rounded card. A compact segmented
 * control sits at the trailing edge of the "降噪控制" header and is visible only while ANC is
 * current. The wrapper reuses the header's own measured height, so the row never grows and the
 * button below it never moves.
 *
 * Colors are sampled from the card itself (the header caption and the selected native mode), so the
 * control stays legible on the translucent card and still follows the host accent. The segments are
 * text only: a three-arc tier glyph is unreadable at this row height, and it also left a visible
 * gap whenever the host failed to resolve the module's drawable.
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
            host.renderLevelChips(projected, views)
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
        private var levelChips = mutableListOf<LevelChip>()
        private var levelTrack: LinearLayout? = null
        private var levelWrapper: FrameLayout? = null
        private var levelParent = WeakReference<ViewGroup>(null)
        private var levelTitleParams: ViewGroup.LayoutParams? = null
        private var levelTitleIndex = -1
        private var levelVisible = false
        private var palette = ChipPalette.FALLBACK
        private var renderedPalette: ChipPalette? = null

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
         * Replaces the section caption with a frame of the caption's own height so the tier control
         * can share the row. The frame never reports a taller row than the caption did: the card
         * container is height-bounded, and every extra pixel pushes the footer button down.
         */
        fun installLevelChips(chips: List<LevelChip>): Boolean {
            val titleView = title ?: return false
            val parent = titleView.parent as? ViewGroup ?: return false
            val index = parent.indexOfChild(titleView).takeIf { it >= 0 } ?: return false
            val params = titleView.layoutParams
            val rowHeight = params.resolveRowHeight(titleView)
            // A wrap-content caption would keep the control glued to the text; the header lives in
            // a vertical stack, so claiming the row width only moves the control to the trailing
            // edge, it does not resize anything.
            val stacked = parent is LinearLayout && parent.orientation == LinearLayout.VERTICAL
            val rowWidth = if (stacked && params.width == ViewGroup.LayoutParams.WRAP_CONTENT) {
                ViewGroup.LayoutParams.MATCH_PARENT
            } else {
                params.width
            }

            val track = LinearLayout(root.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = SEGMENT_CORNER_RADIUS_PX
                    setColor(withAlpha(palette.base, TRACK_ALPHA))
                }
                visibility = View.GONE
            }
            chips.forEach { chip ->
                track.addView(
                    chip.view,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }

            val wrapper = FrameLayout(root.context).apply {
                layoutParams = params.copyWithSize(rowWidth, rowHeight)
                clipChildren = false
                clipToPadding = false
            }
            parent.removeViewAt(index)
            // Keep the caption at its natural width so it never runs underneath the control.
            titleView.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            )
            wrapper.addView(titleView)
            wrapper.addView(
                track,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.END or Gravity.CENTER_VERTICAL,
                ),
            )
            parent.addView(wrapper, index)

            levelWrapper = wrapper
            levelTrack = track
            levelParent = WeakReference(parent)
            levelTitleParams = params
            levelTitleIndex = index
            levelChips = chips.toMutableList()
            return true
        }

        fun bindLevelClicks(listener: (YuanDaoAncLevel) -> Unit) {
            levelChips.forEach { chip ->
                chip.view.setOnClickListener { listener(chip.level) }
            }
        }

        /**
         * [nativeItems] are the cloned mode items in [MODE_ORDER] order; the selected one carries
         * the host accent, the caption carries the host's secondary label color.
         */
        fun renderLevelChips(
            state: YuanDaoFourModeCardPolicy.CardState,
            nativeItems: List<View>,
        ) {
            if (levelTrack == null) return
            palette = samplePalette(state.mode, nativeItems)
            if (renderedPalette != palette) {
                renderedPalette = palette
                levelTrack?.background = GradientDrawable().apply {
                    cornerRadius = SEGMENT_CORNER_RADIUS_PX
                    setColor(withAlpha(palette.base, TRACK_ALPHA))
                }
            }
            setLevelVisible(state.depthVisible)
            levelChips.forEach { chip ->
                val selected = state.depthEnabled && chip.level == state.level
                val enabled = state.depthEnabled && chip.level in state.supportedLevels
                chip.update(selected = selected, enabled = enabled, palette = palette)
            }
        }

        /** Toggles without animation: a skipped animator would leave the control invisible. */
        private fun setLevelVisible(visible: Boolean) {
            if (levelVisible == visible) return
            levelVisible = visible
            levelTrack?.visibility = if (visible) View.VISIBLE else View.GONE
        }

        private fun samplePalette(mode: NoiseMode, nativeItems: List<View>): ChipPalette {
            val base = title?.currentTextColor
                ?.takeIf { Color.alpha(it) > 0x3F }
                ?: ChipPalette.FALLBACK.base
            val selected = nativeItems.getOrNull(MODE_ORDER.indexOf(mode))
                ?.let(::labelColor)
            val accent = selected?.takeIf { colorDistance(it, base) > FALLBACK_ACCENT_DISTANCE }
                ?: root.context.themeColor(android.R.attr.colorControlActivated, ChipPalette.FALLBACK.accent)
                    .takeIf { colorDistance(it, base) > FALLBACK_ACCENT_DISTANCE }
                ?: ChipPalette.FALLBACK.accent
            return ChipPalette(base = base, accent = accent)
        }

        fun restore() {
            levelChips.forEach { chip -> chip.view.setOnClickListener(null) }
            levelChips = mutableListOf()
            levelTrack?.let { track -> (track.parent as? ViewGroup)?.removeView(track) }
            levelTrack = null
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

    /** One segment of the tier control: a short label that fills with the host accent. */
    private class LevelChip(
        val level: YuanDaoAncLevel,
        val view: LinearLayout,
        private val label: TextView,
    ) {
        private var rendered: ChipVisual? = null

        fun update(selected: Boolean, enabled: Boolean, palette: ChipPalette) {
            view.isEnabled = enabled
            view.isClickable = enabled
            view.alpha = if (enabled) ENABLED_ALPHA else DISABLED_ALPHA
            val visual = ChipVisual(selected, palette)
            if (rendered == visual) return
            rendered = visual
            label.setTextColor(if (selected) palette.accent else palette.base)
            view.background = if (selected) {
                GradientDrawable().apply {
                    cornerRadius = SEGMENT_CORNER_RADIUS_PX
                    setColor(withAlpha(palette.accent, SEGMENT_SELECTED_ALPHA))
                }
            } else {
                null
            }
        }
    }

    private data class ChipVisual(val selected: Boolean, val palette: ChipPalette)

    private data class ChipPalette(val base: Int, val accent: Int) {
        companion object {
            val FALLBACK = ChipPalette(base = 0xFFD5D5DC.toInt(), accent = 0xFF3482FF.toInt())
        }
    }

    /** Follows the card's selected accent so the segments match the native modes. */
    private fun Context.themeColor(attr: Int, fallback: Int): Int {
        val values = obtainStyledAttributes(intArrayOf(attr))
        return try {
            values.getColor(0, fallback)
        } finally {
            values.recycle()
        }
    }

    /** Reads a native mode item's caption color, which already encodes the host's accent. */
    private fun labelColor(view: View): Int? = when (view) {
        is TextView -> view.currentTextColor.takeIf { view.text.isNotEmpty() && Color.alpha(it) > 0x3F }
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { labelColor(view.getChildAt(it)) }
        else -> null
    }

    private fun colorDistance(first: Int, second: Int): Int {
        val dr = abs(Color.red(first) - Color.red(second))
        val dg = abs(Color.green(first) - Color.green(second))
        val db = abs(Color.blue(first) - Color.blue(second))
        return dr + dg + db
    }

    private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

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

    private fun Context.dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /** Prefers the caption's own height; a fixed or match-parent height is kept verbatim. */
    private fun ViewGroup.LayoutParams.resolveRowHeight(caption: View): Int {
        if (height > 0) return height
        if (height == ViewGroup.LayoutParams.MATCH_PARENT) return height
        caption.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return caption.measuredHeight.takeIf { it > 0 } ?: caption.context.dp(DEFAULT_ROW_HEIGHT_DP)
    }

    private fun ViewGroup.LayoutParams.copyWithSize(width: Int, height: Int): ViewGroup.LayoutParams =
        when (this) {
            is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(this).also {
                it.width = width
                it.height = height
            }
            is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(this).also {
                it.width = width
                it.height = height
            }
            else -> ViewGroup.LayoutParams(width, height)
        }

    private fun buildLevelChips(context: Context): List<LevelChip> = DEPTH_ORDER.map { level ->
        val chip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(context.dp(SEGMENT_PADDING_H_DP), 0, context.dp(SEGMENT_PADDING_H_DP), 0)
        }
        val label = TextView(context).apply {
            text = LEVEL_LABELS.getValue(level)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, SEGMENT_TEXT_SP)
            maxLines = 1
            includeFontPadding = false
            gravity = Gravity.CENTER
        }
        chip.addView(label)
        LevelChip(level, chip, label)
    }

    private const val COMPONENT = "MiLinkUi"
    private const val SECTION_LABEL = "降噪控制"
    private const val ENABLED_ALPHA = 1.0f
    private const val DISABLED_ALPHA = 0.4f
    private const val SEGMENT_PADDING_H_DP = 10
    private const val SEGMENT_TEXT_SP = 12f
    private const val DEFAULT_ROW_HEIGHT_DP = 20
    private const val TRACK_ALPHA = 0x1C
    private const val SEGMENT_SELECTED_ALPHA = 0x33
    private const val FALLBACK_ACCENT_DISTANCE = 40
    private const val SEGMENT_CORNER_RADIUS_PX = 999f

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
