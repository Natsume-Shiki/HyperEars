package dev.hyperears.hook

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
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
 * native mode slot with four cloned native items and inserts one extra row below it for the depth
 * tiers. Everything is restored on unbind; if the host layout cannot be resolved the card keeps
 * its stock three-state presentation instead of failing the section.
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

        val depthItems = DEPTH_ORDER.map { level ->
            val source = row.items[SOURCE_INDEX.getValue(NoiseMode.ANC)]
            host.createItem(source, LEVEL_LABELS.getValue(level))
                ?: return skipped(address, "depth-item-construction-failed")
        }
        val depthInstalled = host.installDepthRow(depthItems) != null
        if (!depthInstalled) {
            host.restore()
            return skipped(address, "depth-row-unavailable")
        }

        val binding = Binding(host, items, depthItems, address, environment)
        items.forEachIndexed { index, item ->
            item.setOnClickListener { binding.onModeClicked(MODE_ORDER[index]) }
        }
        depthItems.forEachIndexed { index, item ->
            item.setOnClickListener { binding.onLevelClicked(DEPTH_ORDER[index]) }
        }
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
        depthItems: List<View>,
        private val address: String,
        private val environment: MiLinkCardEnvironment,
    ) : MiLinkCardBinding {
        private val items = items.map(::WeakReference)
        private val depthItems = depthItems.map(::WeakReference)
        private var lastRendered: YuanDaoFourModeCardPolicy.CardState? = null

        override fun render(state: EarbudState) {
            val views = items.mapNotNull(WeakReference<View>::get)
            if (views.size != this.items.size) return
            val projected = YuanDaoFourModeCardPolicy.render(state)
            views.forEachIndexed { index, view ->
                view.setNativeChoiceEnabled(projected.enabled)
                view.setSelectedTree(MODE_ORDER[index] == projected.mode)
            }
            depthItems.mapNotNull(WeakReference<View>::get).forEachIndexed { index, view ->
                val level = DEPTH_ORDER[index]
                view.setNativeChoiceEnabled(projected.depthEnabled && level in projected.supportedLevels)
                view.setSelectedTree(projected.depthEnabled && level == projected.level)
            }
            if (lastRendered != projected) {
                lastRendered = projected
                ModuleLog.debug(
                    COMPONENT,
                    "rendered YuanDao four-mode card mode=${projected.mode} level=${projected.level} " +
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
            depthItems.mapNotNull(WeakReference<View>::get).forEach { it.setOnClickListener(null) }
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
        private var depthRow: LinearLayout? = null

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

        fun installDepthRow(items: List<View>): LinearLayout? {
            val parent = container.parent as? ViewGroup ?: return null
            val source = container.layoutParams
            val params = when (source) {
                is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(
                    source.width,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).also {
                    it.setMargins(source.leftMargin, source.topMargin, source.rightMargin, source.bottomMargin)
                }

                else -> LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            val rowView = LinearLayout(root.context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = params
            }
            items.forEach { item ->
                rowView.addView(
                    item,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                added += WeakReference(item)
            }
            val index = (parent.indexOfChild(container) + 1).coerceIn(0, parent.childCount)
            parent.addView(rowView, index)
            depthRow = rowView
            return rowView
        }

        fun restore() {
            depthRow?.let { rowView ->
                (rowView.parent as? ViewGroup)?.removeView(rowView)
            }
            depthRow = null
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

    private const val COMPONENT = "MiLinkUi"
    private const val SECTION_LABEL = "降噪控制"
    private const val ENABLED_ALPHA = 1.0f
    private const val DISABLED_ALPHA = 0.45f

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
        val supportedLevels: Set<YuanDaoAncLevel>,
    )

    fun render(state: EarbudState): CardState {
        val feature = state.features.get<YuanDaoAncLevelFeatureState>()
        val active = state.sessionActive && state.connected
        val mode = state.noiseMode ?: NoiseMode.OFF
        return CardState(
            mode = mode,
            level = feature?.current,
            enabled = active,
            depthEnabled = active && mode == NoiseMode.ANC,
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
