package com.genshinhelper.odin.ui

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.genshinhelper.odin.cv.NativeCvBridge
import com.genshinhelper.odin.cv.PinLabelSummary
import com.genshinhelper.odin.overlay.PinFilterStore
import kotlin.concurrent.thread

/**
 * Landscape HoYoLAB Pin Picker for AYN Odin 2 Pro.
 * Lets you search and pick any exact combination of HoYoLAB pin categories
 * (Oculi, Chests, Seelies, Challenges, Local Specialties, Waypoints, etc.).
 */
class PinPickerActivity : Activity() {

    private lateinit var searchInput: EditText
    private lateinit var summaryText: TextView
    private lateinit var listContainer: LinearLayout

    private var allLabels: List<PinLabelSummary> = emptyList()
    private val selectedIds = HashSet<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        selectedIds.addAll(PinFilterStore.getCustomIds(this))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(15, 18, 26))
            setPadding(20, 14, 20, 14)
        }

        // Top action bar
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 8)
        }
        val title = TextView(this).apply {
            text = "Choose Small Map Pins"
            textSize = 18f
            setTextColor(Color.rgb(245, 224, 175))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val saveBtn = makeBtn("Save & Apply") {
            if (selectedIds.isEmpty()) {
                PinFilterStore.setCustomIds(this, emptySet(), activateCustom = false)
                PinFilterStore.setMode(this, PinFilterStore.MODE_ALL)
                Toast.makeText(this, "Filter set to All Pins", Toast.LENGTH_SHORT).show()
            } else {
                PinFilterStore.setCustomIds(this, selectedIds, activateCustom = true)
                Toast.makeText(this, "Applied ${selectedIds.size} selected pin types!", Toast.LENGTH_SHORT).show()
            }
            setResult(RESULT_OK)
            finish()
        }
        val cancelBtn = makeBtn("Cancel") {
            setResult(RESULT_CANCELED)
            finish()
        }
        topRow.addView(title)
        topRow.addView(saveBtn)
        topRow.addView(cancelBtn)
        root.addView(topRow)

        // Search + Quick preset row
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 8)
        }
        searchInput = EditText(this).apply {
            hint = "Search pins (e.g. chest, oculus, seelie, lotus, scarab)..."
            setHintTextColor(Color.rgb(130, 145, 170))
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(26, 32, 46))
            setPadding(14, 8, 14, 8)
            textSize = 13f
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 10
            }
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        renderList()
                    }
                },
            )
        }
        controlsRow.addView(searchInput)
        controlsRow.addView(makeBtn("+ Oculi") { selectByCategory("oculus") })
        controlsRow.addView(makeBtn("+ Chests") { selectByCategory("chest") })
        controlsRow.addView(makeBtn("+ Puzzles") { selectByCategory("puzzle") })
        controlsRow.addView(makeBtn("+ Waypoints") { selectByCategory("waypoint") })
        controlsRow.addView(makeBtn("Clear") {
            selectedIds.clear()
            renderList()
        })
        root.addView(controlsRow)

        summaryText = TextView(this).apply {
            text = "Loading cached HoYoLAB pin categories..."
            textSize = 12f
            setTextColor(Color.rgb(145, 235, 175))
            setPadding(0, 0, 0, 6)
        }
        root.addView(summaryText)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            setBackgroundColor(Color.rgb(20, 25, 36))
        }
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 8, 12, 12)
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        setContentView(root)
        loadLabelsAsync()
    }

    private fun loadLabelsAsync() {
        val baseDir = (getExternalFilesDir(null) ?: filesDir).absolutePath
        val mapId = intent.getIntExtra(EXTRA_MAP_ID, 2)
        thread(name = "LoadPinLabels") {
            val labels = NativeCvBridge.getPinLabels(baseDir, mapId)
            runOnUiThread {
                allLabels = labels
                if (labels.isEmpty()) {
                    summaryText.text = "No pins cached yet — start the overlay once (or tap Sync Pins) so Teyvat pins download!"
                    summaryText.setTextColor(Color.rgb(252, 211, 77))
                } else {
                    renderList()
                }
            }
        }
    }

    private fun selectByCategory(cat: String) {
        for (item in allLabels) {
            if (item.category == cat) {
                selectedIds.add(item.labelId)
            }
        }
        renderList()
    }

    private fun renderList() {
        val query = searchInput.text?.toString()?.trim()?.lowercase().orEmpty()
        val filtered = if (query.isEmpty()) {
            allLabels
        } else {
            allLabels.filter {
                it.name.lowercase().contains(query) || it.category.lowercase().contains(query)
            }
        }

        // Show selected items first when search is empty so it's easy to review what's checked.
        val sorted = if (query.isEmpty()) {
            filtered.sortedByDescending { selectedIds.contains(it.labelId) }
        } else {
            filtered
        }

        summaryText.text = "Selected: ${selectedIds.size} pin types | Showing ${sorted.size} of ${allLabels.size} categories (empty selection = Show All)"
        listContainer.removeAllViews()

        // 2-column grid rows for crisp landscape Odin 2 browsing
        var i = 0
        while (i < sorted.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            row.addView(makeCheckItem(sorted[i]))
            if (i + 1 < sorted.size) {
                row.addView(makeCheckItem(sorted[i + 1]))
            }
            listContainer.addView(row)
            i += 2
        }
    }

    private fun makeCheckItem(item: PinLabelSummary): CheckBox {
        val checked = selectedIds.contains(item.labelId)
        val tag = when (item.category) {
            "oculus" -> "★ "
            "chest" -> "◆ "
            "puzzle" -> "▲ "
            "waypoint" -> "◇ "
            else -> ""
        }
        return CheckBox(this).apply {
            text = "$tag${item.name} (${item.count})"
            textSize = 12.5f
            isChecked = checked
            setTextColor(
                if (checked) Color.rgb(252, 211, 77) else Color.rgb(220, 228, 240),
            )
            setPadding(6, 6, 10, 6)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnCheckedChangeListener { _, isNowChecked ->
                if (isNowChecked) {
                    selectedIds.add(item.labelId)
                    setTextColor(Color.rgb(252, 211, 77))
                } else {
                    selectedIds.remove(item.labelId)
                    setTextColor(Color.rgb(220, 228, 240))
                }
                summaryText.text = "Selected: ${selectedIds.size} pin types | Total ${allLabels.size} categories"
            }
        }
    }

    private fun makeBtn(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11.5f
            isAllCaps = false
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = 6
            }
        }
    }

    companion object {
        const val EXTRA_MAP_ID = "extra_map_id"
    }
}
