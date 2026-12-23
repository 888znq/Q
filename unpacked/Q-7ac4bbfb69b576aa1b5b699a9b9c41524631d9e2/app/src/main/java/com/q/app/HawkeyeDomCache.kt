package com.q.app

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.Executors

object HawkeyeDomCache {
    private const val SELF_PKG = "com.q.app"
    private const val SYSTEMUI_PKG = "com.android.systemui"
    private const val MIN_SCRAPE_GAP_MS = 550L

    data class DomElement(
        val index: Int,
        val codeName: String,
        val shortCode: String,
        val fullViewId: String,
        val className: String,
        val packageName: String,
        val text: String,
        val contentDesc: String,
        val hintText: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val selected: Boolean,
        val bounds: Rect,
        val cx: Int,
        val cy: Int
    )

    data class DomSnapshot(
        val screenW: Int,
        val screenH: Int,
        val activePkg: String,
        val elements: List<DomElement>,
        val neuralDump: String,
        val capturedAtMs: Long = System.currentTimeMillis()
    )

    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HawkeyeHotDom").apply { isDaemon = true }
    }

    @Volatile var lastDomSnapshot: DomSnapshot? = null
        private set
    @Volatile var lastDomUpdatedAtMs: Long = 0L
        private set
    @Volatile private var lastScheduleMs: Long = 0L

    fun warmHotDomAsync(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && (now - lastScheduleMs) < MIN_SCRAPE_GAP_MS) return
        lastScheduleMs = now
        exec.execute {
            runCatching {
                val snap = scrapeFullDom(maxElements = 140, buildDump = true)
                HawkeyeOverlay.updateDomElements(snap.elements)
                detectOnScreenError(snap)?.let { err ->
                    HawkeyeEngine.reportFrontendFault("UI_SCREEN_ERR", "On-Screen Error Detected", err, snap.neuralDump.take(900))
                }
            }
        }
    }

    fun getHotDomFast(maxAgeMs: Long = 1500L, maxElements: Int = 120): DomSnapshot {
        val cur = lastDomSnapshot
        val age = SystemClock.elapsedRealtime() - lastDomUpdatedAtMs
        if (cur != null && age <= maxAgeMs) return cur
        return scrapeFullDom(maxElements = maxElements, buildDump = true)
    }

    private fun foregroundRoot(svc: AccessibilityService): AccessibilityNodeInfo? {
        runCatching { svc.rootInActiveWindow }.getOrNull()?.let { return it }
        return runCatching {
            svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }?.root
                ?: svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root
        }.getOrNull()
    }

    fun scrapeFullDom(maxElements: Int = 160, buildDump: Boolean = true): DomSnapshot {
        val svc = MyAccessibilityService.instance
            ?: return DomSnapshot(1080, 2400, "offline", emptyList(), "ACCESSIBILITY_NOT_CONNECTED")
        val dm = svc.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)

        val activeRoot = foregroundRoot(svc)
        val activePkg = activeRoot?.packageName?.toString().orEmpty().ifBlank { MyAccessibilityService.lastPackage }
        val skipSelf = activePkg.isNotBlank() && activePkg != SELF_PKG
        val skipSysUi = activePkg != SYSTEMUI_PKG

        val roots = ArrayList<AccessibilityNodeInfo>(8)
        if (activeRoot != null) roots.add(activeRoot)
        runCatching {
            svc.windows?.forEach { w ->
                val r = w.root ?: return@forEach
                val wPkg = r.packageName?.toString().orEmpty()
                if (skipSelf && wPkg == SELF_PKG) return@forEach
                if (skipSysUi && wPkg == SYSTEMUI_PKG) return@forEach
                if (roots.none { it == r }) roots.add(r)
            }
        }

        if (roots.isEmpty()) {
            val emptySnap = DomSnapshot(screenW, screenH, "none", emptyList(), "SCR=${screenW}x${screenH}\nNO_ACTIVE_WINDOW")
            lastDomSnapshot = emptySnap
            lastDomUpdatedAtMs = SystemClock.elapsedRealtime()
            return emptySnap
        }

        val collected = ArrayList<DomElement>(128)
        val seenRectKey = HashMap<String, Int>(256)
        val rect = Rect()
        val queue = ArrayDeque<AccessibilityNodeInfo>(256)
        for (r in roots) queue.addLast(r)

        val maxVisited = if (maxElements <= 80) 900 else 2200
        var visited = 0
        while (queue.isNotEmpty() && visited < maxVisited) {
            val n = queue.removeFirst()
            visited++

            val childCount = n.childCount
            for (i in 0 until childCount) {
                n.getChild(i)?.let { queue.addLast(it) }
            }

            if (!n.isVisibleToUser) continue
            val nodePkg = n.packageName?.toString().orEmpty()
            if (skipSelf && nodePkg == SELF_PKG) continue

            n.getBoundsInScreen(rect)
            if (rect.width() <= 2 || rect.height() <= 2) continue
            if (rect.right <= 0 || rect.bottom <= 0 || rect.left >= screenW || rect.top >= screenH) continue

            val fullVid = n.viewIdResourceName?.trim().orEmpty()
            val shortVid = if (fullVid.contains(":id/")) fullVid.substringAfter(":id/") else fullVid
            val rawCls = n.className?.toString().orEmpty()
            val simpleCls = rawCls.substringAfterLast('.', rawCls).ifBlank { "View" }
            val txt = n.text?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                n.hintText?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            } else ""

            val clickable = n.isClickable
            val editable = n.isEditable
            val scrollable = n.isScrollable
            val checkable = n.isCheckable
            val isLeaf = childCount == 0

            val meaningful = clickable || editable || scrollable || checkable ||
                fullVid.isNotEmpty() || txt.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() || isLeaf
            if (!meaningful) continue

            val coversScreen = rect.width() >= (screenW * 0.96f) && rect.height() >= (screenH * 0.90f)
            if (coversScreen && !clickable && !editable && txt.isEmpty() && desc.isEmpty() && fullVid.isEmpty()) continue

            val codeName = when {
                fullVid.isNotEmpty() -> fullVid
                desc.isNotEmpty() -> "$simpleCls:${slugifyCode(desc)}"
                txt.isNotEmpty() -> "$simpleCls:${slugifyCode(txt)}"
                hint.isNotEmpty() -> "$simpleCls:${slugifyCode(hint)}"
                else -> simpleCls
            }
            val shortCode = when {
                shortVid.isNotEmpty() -> shortVid.take(22)
                desc.isNotEmpty() -> desc.take(18)
                txt.isNotEmpty() -> txt.take(18)
                hint.isNotEmpty() -> hint.take(18)
                else -> simpleCls.take(16)
            }

            val cx = rect.centerX().coerceIn(0, screenW - 1)
            val cy = rect.centerY().coerceIn(0, screenH - 1)
            val rectKey = "${rect.left / 4},${rect.top / 4},${rect.right / 4},${rect.bottom / 4}"

            val candidate = DomElement(
                index = 0,
                codeName = codeName,
                shortCode = shortCode,
                fullViewId = fullVid,
                className = simpleCls,
                packageName = nodePkg.ifBlank { activePkg },
                text = txt.take(64),
                contentDesc = desc.take(54),
                hintText = hint.take(40),
                clickable = clickable,
                editable = editable,
                scrollable = scrollable,
                checkable = checkable,
                checked = n.isChecked,
                selected = n.isSelected,
                bounds = Rect(rect),
                cx = cx,
                cy = cy
            )

            val prevIdx = seenRectKey[rectKey]
            if (prevIdx != null) {
                if (domRichnessScore(candidate) > domRichnessScore(collected[prevIdx])) {
                    collected[prevIdx] = candidate
                }
            } else {
                seenRectKey[rectKey] = collected.size
                collected.add(candidate)
            }
        }

        val ranked = collected
            .sortedWith(
                compareByDescending<DomElement> { it.clickable || it.editable || it.fullViewId.isNotEmpty() }
                    .thenBy { it.bounds.top / 24 }
                    .thenBy { it.bounds.left }
            )
            .take(maxElements.coerceIn(40, 240))
            .mapIndexed { idx, el -> el.copy(index = idx + 1) }

        val dumpStr = if (buildDump) {
            val sb = StringBuilder(ranked.size * 52 + 96)
            sb.append("SCR=").append(screenW).append('x').append(screenH)
                .append(" PKG=").append(activePkg.ifBlank { "unknown" })
                .append(" N=").append(ranked.size).append('\n')
            for (el in ranked) {
                val tag = when {
                    el.editable -> "E"
                    el.clickable -> "C"
                    el.scrollable -> "S"
                    else -> "T"
                }
                sb.append('#').append(el.index).append(tag).append(' ').append(el.shortCode)
                if (el.text.isNotEmpty() && !el.text.equals(el.shortCode, ignoreCase = true)) {
                    sb.append(" \"").append(el.text.take(36).replace('"', '\'')).append('"')
                } else if (el.contentDesc.isNotEmpty() && !el.contentDesc.equals(el.shortCode, ignoreCase = true)) {
                    sb.append(" \"").append(el.contentDesc.take(32).replace('"', '\'')).append('"')
                }
                sb.append('@').append(el.cx).append(',').append(el.cy).append('\n')
            }
            sb.toString()
        } else ""

        val snap = DomSnapshot(screenW, screenH, activePkg, ranked, dumpStr)
        lastDomSnapshot = snap
        lastDomUpdatedAtMs = SystemClock.elapsedRealtime()
        return snap
    }

    private fun detectOnScreenError(snap: DomSnapshot): String? {
        if (snap.activePkg != SELF_PKG && snap.activePkg != "android") return null
        val patterns = listOf(
            "keeps stopping", "isn't responding", "has stopped",
            "502 bad gateway", "503 service unavailable", "application error",
            "webpage not available", "err_name_not_resolved", "err_connection_refused",
            "ai bridge error", "dev_hub init failed", "patch http error", "render deploy failed"
        )
        for (el in snap.elements) {
            val combined = (el.text + " " + el.contentDesc).trim()
            if (combined.isEmpty()) continue
            val low = combined.lowercase()
            if (patterns.any { low.contains(it) }) {
                return "pkg=${snap.activePkg} node=#${el.index}(${el.shortCode}): ${combined.take(120)}"
            }
        }
        return null
    }

    private fun domRichnessScore(el: DomElement): Int {
        var s = 0
        if (el.fullViewId.isNotEmpty()) s += 5
        if (el.editable) s += 4
        if (el.clickable) s += 3
        if (el.text.isNotEmpty()) s += 2
        if (el.contentDesc.isNotEmpty()) s += 2
        if (el.scrollable) s += 1
        return s
    }

    private fun slugifyCode(raw: String): String {
        val sb = StringBuilder(24)
        var lastUnder = false
        for (ch in raw.lowercase()) {
            if ((ch in 'a'..'z') || (ch in '0'..'9')) {
                sb.append(ch); lastUnder = false
            } else if (!lastUnder && sb.isNotEmpty()) {
                sb.append('_'); lastUnder = true
            }
            if (sb.length >= 24) break
        }
        return sb.toString().trimEnd('_').ifBlank { "node" }
    }
}
