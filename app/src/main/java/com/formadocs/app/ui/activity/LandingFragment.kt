package com.formadocs.app.ui.activity

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.formadocs.app.BuildConfig
import com.formadocs.app.R
import com.formadocs.app.background.AppPreferences
import com.formadocs.app.background.MimeTypeResolver
import com.formadocs.app.background.NewDocumentTemplate
import com.formadocs.app.background.RecentDocumentList
import com.formadocs.app.background.UpdateChecker
import com.formadocs.app.nonfree.AnalyticsConstants
import com.formadocs.app.ui.SnackbarHelper
import com.formadocs.app.ui.widget.DocumentCategory
import com.formadocs.app.ui.widget.DocumentIcon
import com.formadocs.app.ui.widget.LandingAdapter
import com.formadocs.app.ui.widget.LandingItem
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.floatingactionbutton.FloatingActionButton

/**
 * The screen Forma Docs opens on: search & category filter, recently opened documents, and
 * settings.
 */
class LandingFragment : Fragment(), LandingAdapter.Listener {

    private lateinit var viewModel: LandingViewModel

    private enum class SortOrder {
        RECENT,
        NAME_ASC,
        NAME_DESC,
    }

    private lateinit var adapter: LandingAdapter
    private lateinit var list: RecyclerView
    private lateinit var fab: ExtendedFloatingActionButton
    private lateinit var newFab: FloatingActionButton
    private lateinit var searchInput: EditText
    private lateinit var searchClear: ImageButton
    private lateinit var sortButton: ImageButton
    private lateinit var filterChips: ChipGroup

    private var lastState: LandingViewModel.State? = null
    private var lastDocuments: List<RecentDocumentList.Entry> = emptyList()
    private var searchQuery: String = ""
    private var selectedCategory: DocumentCategory = DocumentCategory.ALL
    private var sortOrder: SortOrder = SortOrder.RECENT

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_landing, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        viewModel = ViewModelProvider(this)[LandingViewModel::class.java]

        adapter = LandingAdapter(this)

        list = view.findViewById(R.id.landing_list)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter

        fab = view.findViewById(R.id.landing_open_fab)
        fab.setOnClickListener {
            mainActivity.analyticsManager.report("fab_open")

            mainActivity.findDocument()
        }

        newFab = view.findViewById(R.id.landing_new_fab)
        newFab.setOnClickListener { showNewDocumentPicker() }

        searchInput = view.findViewById(R.id.landing_search_input)
        searchClear = view.findViewById(R.id.landing_search_clear)
        sortButton = view.findViewById(R.id.landing_sort_button)
        filterChips = view.findViewById(R.id.landing_filter_chips)

        val savedSort = AppPreferences.of(requireContext()).getString(PREF_SORT_ORDER, null)
        sortOrder = SortOrder.entries.firstOrNull { it.name == savedSort } ?: SortOrder.RECENT
        sortButton.setOnClickListener { showSortDialog() }

        searchInput.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) = Unit

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
                    Unit

                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    searchClear.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                    lastState?.let { render(it) }
                }
            }
        )

        searchClear.setOnClickListener { searchInput.text.clear() }

        filterChips.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCategory =
                when (checkedIds.firstOrNull()) {
                    R.id.chip_filter_docs -> DocumentCategory.DOCS
                    R.id.chip_filter_sheets -> DocumentCategory.SHEETS
                    R.id.chip_filter_slides -> DocumentCategory.SLIDES
                    R.id.chip_filter_pdf -> DocumentCategory.PDF
                    R.id.chip_filter_other -> DocumentCategory.OTHER
                    else -> DocumentCategory.ALL
                }
            lastState?.let { render(it) }
        }

        attachSwipeToRemove()

        viewModel.state.observe(viewLifecycleOwner) { state -> render(state) }
    }

    override fun onResume() {
        super.onResume()

        viewModel.reload()
    }

    fun setLandingVisible(visible: Boolean) {
        if (!::viewModel.isInitialized) {
            return
        }

        if (visible) {
            viewModel.reload()
        }
    }

    fun refresh() {
        if (!::viewModel.isInitialized) {
            return
        }

        viewModel.refresh()
    }

    private fun render(state: LandingViewModel.State) {
        lastState = state
        lastDocuments = state.documents

        val items = ArrayList<LandingItem>()

        if (state.documents.isEmpty()) {
            items.add(LandingItem.Open())
        } else {
            val filtered =
                state.documents.filter { doc ->
                    val matchesCategory =
                        selectedCategory == DocumentCategory.ALL ||
                            DocumentIcon.categoryFor(doc.filename, doc.fileType) == selectedCategory
                    val matchesQuery =
                        searchQuery.isEmpty() ||
                            doc.filename.contains(searchQuery, ignoreCase = true)
                    matchesCategory && matchesQuery
                }

            if (filtered.isEmpty()) {
                items.add(LandingItem.Header(R.string.landing_section_recent))
                items.add(LandingItem.EmptyFilter())
            } else {
                val pinned = sortEntries(filtered.filter { it.uri in state.pinnedUris })
                val unpinned = sortEntries(filtered.filter { it.uri !in state.pinnedUris })

                if (pinned.isNotEmpty()) {
                    items.add(LandingItem.Header(R.string.landing_section_pinned))
                    for (document in pinned) {
                        items.add(
                            LandingItem.Document(
                                document.filename,
                                Uri.parse(document.uri),
                                documentSubtitle(document.filename, document.lastOpenedAt),
                                document.fileType,
                                pinned = true,
                            )
                        )
                    }
                }

                if (unpinned.isNotEmpty()) {
                    items.add(LandingItem.Header(R.string.landing_section_recent))
                    for (document in unpinned) {
                        items.add(
                            LandingItem.Document(
                                document.filename,
                                Uri.parse(document.uri),
                                documentSubtitle(document.filename, document.lastOpenedAt),
                                document.fileType,
                                pinned = false,
                            )
                        )
                    }
                }
            }
        }

        items.add(
            LandingItem.Header(
                R.string.landing_section_intro,
                LandingItem.SECTION_INTRO,
                state.introExpanded,
            )
        )
        if (state.introExpanded) {
            items.add(LandingItem.Intro())
        }

        items.add(
            LandingItem.Header(
                R.string.landing_section_settings,
                LandingItem.SECTION_SETTINGS,
                state.settingsExpanded,
            )
        )
        if (state.settingsExpanded) {
            items.add(
                LandingItem.Setting(
                    LandingItem.SETTING_PAGINATION,
                    R.string.landing_pagination_title,
                    R.string.landing_pagination_body,
                    state.paginationEnabled,
                )
            )

            items.add(
                LandingItem.Setting(
                    LandingItem.SETTING_CATCH_ALL,
                    R.string.landing_catch_all_title,
                    R.string.landing_intro_open_all,
                    state.catchAllEnabled,
                )
            )

            items.add(
                LandingItem.Action(
                    LandingItem.ACTION_CHECK_UPDATES,
                    R.string.landing_check_updates,
                    R.drawable.ic_system_update,
                )
            )

            if (state.documents.isNotEmpty()) {
                items.add(
                    LandingItem.Action(
                        LandingItem.ACTION_CLEAR_RECENT,
                        R.string.landing_clear_recent,
                        R.drawable.ic_delete_sweep,
                    )
                )
            }
        }

        adapter.submitList(items)
    }

    /** Formats e.g. "DOCX · 2 hours ago" or "PDF". */
    private fun documentSubtitle(filename: String, lastOpenedAt: Long): String? {
        val ext = MimeTypeResolver.parseExtension(filename)?.uppercase()
        val time = lastOpenedLabel(lastOpenedAt)
        return when {
            ext != null && time != null -> "$ext · $time"
            ext != null -> ext
            else -> time
        }
    }

    private fun attachSwipeToRemove() {
        val callback =
            object :
                ItemTouchHelper.SimpleCallback(
                    0,
                    ItemTouchHelper.START or ItemTouchHelper.END,
                ) {

                override fun onMove(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder,
                    target: RecyclerView.ViewHolder,
                ): Boolean = false

                override fun getSwipeDirs(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder,
                ): Int =
                    if (adapter.isRemovable(viewHolder.bindingAdapterPosition))
                        super.getSwipeDirs(recyclerView, viewHolder)
                    else 0

                override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                    val item = adapter.itemAt(viewHolder.bindingAdapterPosition)
                    if (item is LandingItem.Document) {
                        removeWithUndo(item)
                    }
                }
            }

        ItemTouchHelper(callback).attachToRecyclerView(list)
    }

    private fun removeWithUndo(document: LandingItem.Document) {
        val entry = entryFor(document) ?: return

        val index = lastDocuments.indexOfFirst { it.uri == entry.uri }

        mainActivity.analyticsManager.report("recent_removed")

        viewModel.removeRecentDocument(document.uri)

        SnackbarHelper.show(
            requireActivity(),
            R.string.landing_recent_removed,
            R.string.landing_undo,
            { viewModel.restoreRecentDocument(entry, index) },
            isIndefinite = false,
            isError = false,
        )
    }

    private fun entryFor(document: LandingItem.Document): RecentDocumentList.Entry? {
        val uri = document.uri.toString()

        return lastDocuments.firstOrNull { it.uri == uri }
    }

    private fun lastOpenedLabel(lastOpenedAt: Long): String? {
        if (lastOpenedAt <= 0) {
            return null
        }

        return DateUtils.getRelativeTimeSpanString(
                lastOpenedAt,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS,
            )
            .toString()
    }

    override fun onDocumentClicked(document: LandingItem.Document) {
        mainActivity.analyticsManager.report(
            AnalyticsConstants.EVENT_SELECT_CONTENT,
            AnalyticsConstants.PARAM_CONTENT_TYPE,
            "recent",
        )

        mainActivity.loadUri(document.uri)
    }

    override fun onPinToggled(document: LandingItem.Document) {
        viewModel.togglePin(document.uri)
    }

    override fun onActionClicked(action: Int) {
        when (action) {
            LandingItem.ACTION_SUPPORT -> mainActivity.offerSupport()
            LandingItem.ACTION_SPONSOR -> mainActivity.openSponsorPage()
            LandingItem.ACTION_PRIVACY_OPTIONS -> mainActivity.showPrivacyOptions()
            LandingItem.ACTION_CHECK_UPDATES -> checkForUpdates()
            LandingItem.ACTION_CLEAR_RECENT -> confirmClearRecent()
        }
    }

    private fun sortEntries(
        entries: List<RecentDocumentList.Entry>
    ): List<RecentDocumentList.Entry> =
        when (sortOrder) {
            SortOrder.RECENT -> entries
            SortOrder.NAME_ASC -> entries.sortedBy { it.filename.lowercase() }
            SortOrder.NAME_DESC -> entries.sortedByDescending { it.filename.lowercase() }
        }

    private fun showSortDialog() {
        val options =
            arrayOf(
                getString(R.string.sort_recent),
                getString(R.string.sort_name_asc),
                getString(R.string.sort_name_desc),
            )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sort_dialog_title)
            .setSingleChoiceItems(options, sortOrder.ordinal) { dialog, which ->
                sortOrder = SortOrder.entries[which]
                AppPreferences.of(requireContext())
                    .edit()
                    .putString(PREF_SORT_ORDER, sortOrder.name)
                    .apply()
                lastState?.let { render(it) }
                dialog.dismiss()
            }
            .show()
    }

    private fun confirmClearRecent() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.clear_recent_dialog_title)
            .setMessage(R.string.clear_recent_dialog_message)
            .setPositiveButton(R.string.clear_recent_confirm) { _, _ ->
                viewModel.clearRecentDocuments()
                SnackbarHelper.show(
                    requireActivity(),
                    R.string.landing_recent_cleared,
                    null,
                    isIndefinite = false,
                    isError = false,
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun checkForUpdates() {
        val activity = activity ?: return
        SnackbarHelper.show(
            activity,
            R.string.update_checking,
            null,
            isIndefinite = false,
            isError = false,
        )

        UpdateChecker.check(BuildConfig.VERSION_NAME) { result ->
            val currentActivity = getActivity() ?: return@check
            if (!isAdded) return@check

            when (result) {
                is UpdateChecker.Result.UpToDate -> {
                    SnackbarHelper.show(
                        currentActivity,
                        getString(R.string.update_up_to_date, result.currentVersion),
                        null,
                        isIndefinite = false,
                        isError = false,
                    )
                }

                is UpdateChecker.Result.UpdateAvailable -> {
                    SnackbarHelper.dismiss(currentActivity)
                    val message =
                        result.changelog.ifBlank { getString(R.string.update_available_fallback) }
                    MaterialAlertDialogBuilder(currentActivity)
                        .setTitle(getString(R.string.update_available_title, result.latestVersion))
                        .setMessage(message)
                        .setPositiveButton(R.string.update_available_open) { _, _ ->
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(result.releaseUrl)))
                        }
                        .setNegativeButton(R.string.not_now, null)
                        .show()
                }

                UpdateChecker.Result.Error -> {
                    SnackbarHelper.show(
                        currentActivity,
                        R.string.update_check_failed,
                        null,
                        isIndefinite = false,
                        isError = true,
                    )
                }
            }
        }
    }

    override fun onOpenClicked() {
        mainActivity.analyticsManager.report("landing_open")

        mainActivity.findDocument()
    }

    private fun showNewDocumentPicker() {
        val templates = NewDocumentTemplate.values()
        val labels = templates.map { getString(it.labelRes) }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.new_doc_dialog_title)
            .setItems(labels) { _, which -> mainActivity.createNewDocument(templates[which]) }
            .show()
    }

    override fun onSectionToggled(section: Int) {
        val expanded =
            when (section) {
                LandingItem.SECTION_INTRO -> viewModel.toggleIntro()
                LandingItem.SECTION_SETTINGS -> viewModel.toggleSettings()
                else -> return
            }

        mainActivity.analyticsManager.report(
            if (section == LandingItem.SECTION_INTRO) "intro_section" else "settings_section",
            AnalyticsConstants.PARAM_CONTENT_TYPE,
            if (expanded) "unfolded" else "folded",
        )
    }

    override fun onSettingChanged(setting: Int, enabled: Boolean) {
        when (setting) {
            LandingItem.SETTING_PAGINATION -> {
                viewModel.setPaginationEnabled(enabled)

                mainActivity.analyticsManager.report(
                    if (enabled) "pagination_enabled" else "pagination_disabled"
                )
            }

            LandingItem.SETTING_CATCH_ALL -> {
                viewModel.setCatchAllEnabled(enabled)

                mainActivity.analyticsManager.report(
                    if (enabled) "catch_all_enabled" else "catch_all_disabled"
                )
            }
        }
    }

    private val mainActivity: MainActivity
        get() = requireActivity() as MainActivity

    companion object {
        const val FRAGMENT_TAG: String = "landing_fragment"
        private const val PREF_SORT_ORDER: String = "landing_sort_order"
    }
}
