/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.viewer.document

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.github.chrisbanes.photoview.PhotoView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.lightning.files.R
import com.lightning.files.app.clipboardManager
import com.lightning.files.databinding.DocumentViewerFragmentBinding
import com.lightning.files.file.MimeType
import com.lightning.files.provider.common.newInputStream
import com.lightning.files.provider.common.newOutputStream
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.copyText
import com.lightning.files.util.extraPath
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.showToast
import com.lightning.files.util.startActivitySafe
import java8.nio.file.Path
import java8.nio.file.StandardOpenOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

class DocumentViewerFragment : Fragment() {
    private val args by args<Args>()
    private lateinit var binding: DocumentViewerFragmentBinding

    private var tempFile: File? = null
    private var resolvedExtension: String = ""
    private var loadedContent: DocumentContent? = null
    private var pdfRenderer: PdfRenderer? = null
    private var pdfPfd: ParcelFileDescriptor? = null
    private var wordTextScaleSp = 15f
    private var useThemeColors = true
    private var searchQuery = ""
    private var activeSheetIndex = 0
    private var hasUnsavedChanges = false

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.doc_viewer_unsaved_title)
                .setMessage(R.string.doc_viewer_unsaved_message)
                .setPositiveButton(R.string.save) { _, _ -> saveDocument(closeAfter = true) }
                .setNeutralButton(R.string.doc_viewer_discard) { _, _ ->
                    setUnsaved(false)
                    requireActivity().finish()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = DocumentViewerFragmentBinding.inflate(inflater, container, false)
        .also { binding = it }
        .root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)

        val intent = args.intent
        val path = intent.extraPath
        val uri = intent.data
        val displayName = resolveDisplayName(path, uri)

        binding.toolbar.title = displayName
        binding.toolbar.setNavigationOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
        binding.toolbar.inflateMenu(R.menu.document_viewer_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_save -> {
                    saveDocument(closeAfter = false)
                    true
                }
                R.id.action_add_item -> {
                    handleAddItem()
                    true
                }
                R.id.action_search -> {
                    binding.searchBarContainer.isVisible = !binding.searchBarContainer.isVisible
                    if (!binding.searchBarContainer.isVisible) {
                        binding.searchEdit.setText("")
                        applySearchQuery("")
                    } else {
                        binding.searchEdit.requestFocus()
                    }
                    true
                }
                R.id.action_text_size -> {
                    showTextSizeDialog()
                    true
                }
                R.id.action_use_theme_colors -> {
                    useThemeColors = !useThemeColors
                    item.isChecked = useThemeColors
                    when (val content = loadedContent) {
                        is DocumentContent.Word -> refreshWordAdapter(content)
                        is DocumentContent.Presentation -> refreshPresentationAdapter(content)
                        else -> {}
                    }
                    true
                }
                R.id.action_open_external -> {
                    openExternally()
                    true
                }
                else -> false
            }
        }
        binding.searchEdit.doAfterTextChanged {
            applySearchQuery(it?.toString().orEmpty().trim())
        }
        binding.openExternalFallbackButton.setOnClickListener { openExternally() }

        loadDocument(path, uri, intent.type, displayName)
    }

    private fun setUnsaved(dirty: Boolean) {
        hasUnsavedChanges = dirty
        backCallback.isEnabled = dirty
        binding.toolbar.menu.findItem(R.id.action_save)?.isVisible = dirty
    }

    private fun loadDocument(path: Path?, uri: Uri?, mimeType: String?, displayName: String) {
        binding.progress.isVisible = true
        binding.errorLayout.isVisible = false
        val appContext = requireContext().applicationContext
        val rawExt = displayName.substringAfterLast('.', "")
        resolvedExtension = DocumentParser.resolveExtension(rawExt, mimeType)

        lifecycleScope.launch {
            try {
                val content = withContext(Dispatchers.IO) {
                    val file = materializeToFile(appContext, path, uri, resolvedExtension)
                    tempFile = file
                    DocumentParser.parse(file, resolvedExtension, mimeType)
                }
                if (!isAdded) return@launch
                loadedContent = content
                binding.progress.isVisible = false
                bindContent(content)
            } catch (e: Throwable) {
                if (!isAdded) return@launch
                binding.progress.isVisible = false
                binding.errorLayout.isVisible = true
                binding.errorText.text = e.localizedMessage
                    ?: e.cause?.localizedMessage
                    ?: "${e::class.java.simpleName}: ${getString(R.string.doc_viewer_load_error)}"
            }
        }
    }

    @Throws(IOException::class)
    private fun materializeToFile(
        context: android.content.Context,
        path: Path?,
        uri: Uri?,
        ext: String
    ): File {
        val cacheFolder = File(context.cacheDir, "doc_viewer").apply { mkdirs() }
        val suffix = if (ext.isNotBlank()) ".${ext.lowercase()}" else ".tmp"
        val outFile = File.createTempFile("doc_", suffix, cacheFolder)
        val inputStream = when {
            path != null -> path.newInputStream()
            uri != null -> context.contentResolver.openInputStream(uri)
                ?: throw IOException("Cannot open URI: $uri")
            else -> throw IOException("Missing document source")
        }
        inputStream.use { input ->
            FileOutputStream(outFile).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        return outFile
    }

    private fun saveDocument(closeAfter: Boolean) {
        val content = loadedContent ?: return
        val srcFile = tempFile ?: return
        if (!content.isEditable) return
        val path = args.intent.extraPath
        val uri = args.intent.data
        val appContext = requireContext().applicationContext
        binding.progress.isVisible = true

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val outTmp = File.createTempFile("doc_save_", ".$resolvedExtension", srcFile.parentFile)
                    try {
                        DocumentWriter.write(srcFile, outTmp, content, resolvedExtension)
                        val outStream = when {
                            path != null -> path.newOutputStream(
                                StandardOpenOption.WRITE,
                                StandardOpenOption.CREATE,
                                StandardOpenOption.TRUNCATE_EXISTING
                            )
                            uri != null -> appContext.contentResolver.openOutputStream(uri, "wt")
                                ?: appContext.contentResolver.openOutputStream(uri)
                                ?: throw IOException("Cannot open destination for writing")
                            else -> throw IOException("Missing destination")
                        }
                        outStream.use { output ->
                            FileInputStream(outTmp).use { input -> input.copyTo(output, 64 * 1024) }
                        }
                        outTmp.copyTo(srcFile, overwrite = true)
                    } finally {
                        outTmp.delete()
                    }
                }
                if (!isAdded) return@launch
                binding.progress.isVisible = false
                setUnsaved(false)
                showToast(R.string.doc_viewer_saved)
                if (closeAfter) requireActivity().finish()
            } catch (e: Throwable) {
                if (!isAdded) return@launch
                binding.progress.isVisible = false
                showToast(e.localizedMessage ?: getString(R.string.doc_viewer_save_failed))
            }
        }
    }

    private fun handleAddItem() {
        val content = loadedContent ?: return
        when (content) {
            is DocumentContent.Spreadsheet -> if (content.isEditable) {
                val sheet = content.sheets.getOrNull(activeSheetIndex) ?: return
                sheet.rows.add(MutableList(sheet.columnCount) { "" })
                setUnsaved(true)
                refreshSpreadsheetAdapter(sheet)
                binding.spreadsheetRecyclerView.scrollToPosition(sheet.rows.size)
            }
            is DocumentContent.Word -> if (content.isEditable) {
                showEditTextDialog(getString(R.string.doc_viewer_add_paragraph), "") { newText ->
                    if (newText.isNotEmpty()) {
                        content.blocks.add(WordBlock.Paragraph(listOf(TextRun(newText))))
                        setUnsaved(true)
                        refreshWordAdapter(content)
                        binding.recyclerView.scrollToPosition(content.blocks.size - 1)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun bindContent(content: DocumentContent) {
        when (content) {
            is DocumentContent.Pdf -> bindPdf(content)
            is DocumentContent.Spreadsheet -> bindSpreadsheet(content)
            is DocumentContent.Word -> bindWord(content)
            is DocumentContent.Presentation -> bindPresentation(content)
        }
    }

    private fun bindPdf(content: DocumentContent.Pdf) {
        binding.toolbar.subtitle = "${content.formatBadge} · ${content.pageCount} pages"
        binding.toolbar.menu.findItem(R.id.action_search)?.isVisible = false
        binding.toolbar.menu.findItem(R.id.action_text_size)?.isVisible = false
        binding.toolbar.menu.findItem(R.id.action_add_item)?.isVisible = false
        binding.toolbar.menu.findItem(R.id.action_use_theme_colors)?.apply {
            isVisible = true
            isChecked = useThemeColors
        }

        val pfd = ParcelFileDescriptor.open(content.file, ParcelFileDescriptor.MODE_READ_ONLY)
        pdfPfd = pfd
        val renderer = PdfRenderer(pfd)
        pdfRenderer = renderer

        binding.recyclerView.isVisible = true
        val layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.layoutManager = layoutManager
        binding.recyclerView.adapter = PdfPageAdapter(renderer)
        attachPdfZoomListener(binding.recyclerView)

        binding.pagePillCard.isVisible = renderer.pageCount > 0
        updatePagePill(1, renderer.pageCount)
        binding.recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val pos = if (!rv.canScrollVertically(1)) {
                    renderer.pageCount - 1
                } else {
                    val first = layoutManager.findFirstVisibleItemPosition()
                    val last = layoutManager.findLastVisibleItemPosition()
                    if (first < 0) return
                    var bestPos = first
                    var bestVisible = -1
                    for (i in first..last) {
                        val child = layoutManager.findViewByPosition(i) ?: continue
                        val top = maxOf(0, child.top)
                        val bottom = minOf(rv.height, child.bottom)
                        val visible = (bottom - top).coerceAtLeast(0)
                        if (visible > bestVisible) {
                            bestVisible = visible
                            bestPos = i
                        }
                    }
                    bestPos
                }
                if (pos >= 0) updatePagePill(pos + 1, renderer.pageCount)
            }
        })
        binding.pagePillCard.setOnClickListener {
            showJumpDialog(renderer.pageCount, getString(R.string.doc_viewer_jump_page)) { page ->
                binding.recyclerView.scrollToPosition((page - 1).coerceIn(0, renderer.pageCount - 1))
            }
        }
    }

    private fun attachPdfZoomListener(rv: RecyclerView) {
        var scale = 1f
        var lastX = 0f
        var panX = 0f
        var isPanning = false

        fun applyTransform() {
            rv.pivotX = rv.width / 2f
            rv.pivotY = rv.height / 2f
            rv.scaleX = scale
            rv.scaleY = scale
            val maxPanX = (rv.width * (scale - 1f)) / 2f
            panX = panX.coerceIn(-maxPanX, maxPanX)
            rv.translationX = panX
        }

        val scaleDetector = ScaleGestureDetector(rv.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                rv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scale = (scale * detector.scaleFactor).coerceIn(1f, 5f)
                applyTransform()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                rv.setLayerType(View.LAYER_TYPE_NONE, null)
                rv.invalidate()
            }
        })

        val gestureDetector = GestureDetector(rv.context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                scale = if (scale > 1.2f) 1f else 2.5f
                if (scale <= 1f) panX = 0f
                applyTransform()
                return true
            }
        })

        rv.setOnTouchListener { _, event ->
            val parentEvent = MotionEvent.obtain(event)
            parentEvent.transform(rv.matrix)
            gestureDetector.onTouchEvent(parentEvent)
            scaleDetector.onTouchEvent(parentEvent)
            parentEvent.recycle()
            if (scaleDetector.isInProgress) {
                isPanning = false
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    isPanning = scale > 1f
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isPanning && scale > 1f && event.pointerCount == 1) {
                        val dx = event.rawX - lastX
                        lastX = event.rawX
                        panX += dx
                        applyTransform()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isPanning = false
                }
            }
            false
        }
    }

    private fun bindSpreadsheet(content: DocumentContent.Spreadsheet) {
        val sheets = content.sheets
        val baseSub = if (sheets.size == 1) {
            "${content.formatBadge} · ${sheets[0].rows.size} rows"
        } else {
            "${content.formatBadge} · ${sheets.size} sheets"
        }
        binding.toolbar.subtitle = if (content.isEditable) "$baseSub · Tap cell to edit" else baseSub
        binding.toolbar.menu.findItem(R.id.action_text_size)?.isVisible = false
        binding.toolbar.menu.findItem(R.id.action_add_item)?.apply {
            isVisible = content.isEditable
            setTitle(R.string.doc_viewer_add_row)
        }

        binding.spreadsheetHorizontalScroll.isVisible = true
        binding.spreadsheetRecyclerView.layoutManager = LinearLayoutManager(requireContext())

        fun showSheet(index: Int) {
            activeSheetIndex = index
            refreshSpreadsheetAdapter(sheets[index])
        }

        if (sheets.size > 1) {
            binding.sheetTabsScroll.isVisible = true
            binding.sheetChipGroup.removeAllViews()
            sheets.forEachIndexed { idx, sheet ->
                val chip = Chip(requireContext()).apply {
                    text = sheet.name
                    isCheckable = true
                    isChecked = idx == 0
                    setOnClickListener { showSheet(idx) }
                }
                binding.sheetChipGroup.addView(chip)
            }
        }
        showSheet(0)
    }

    private fun refreshSpreadsheetAdapter(sheet: SpreadsheetSheet) {
        val editable = loadedContent?.isEditable == true
        binding.spreadsheetRecyclerView.adapter = SpreadsheetAdapter(
            sheet = sheet,
            query = searchQuery,
            onCellClick = { rowIdx, colIdx, value ->
                if (!editable) {
                    if (value.isNotEmpty()) clipboardManager.copyText(value, requireContext())
                } else {
                    showEditTextDialog(
                        title = getString(R.string.doc_viewer_edit_cell),
                        initialValue = value,
                        neutralCopyValue = value
                    ) { updated ->
                        while (sheet.rows[rowIdx].size <= colIdx) sheet.rows[rowIdx].add("")
                        if (sheet.rows[rowIdx][colIdx] != updated) {
                            sheet.rows[rowIdx][colIdx] = updated
                            setUnsaved(true)
                            refreshSpreadsheetAdapter(sheet)
                        }
                    }
                }
            }
        )
    }

    private fun bindWord(content: DocumentContent.Word) {
        binding.toolbar.subtitle = "${content.formatBadge} · ${content.blocks.size} blocks"
        binding.toolbar.menu.findItem(R.id.action_add_item)?.apply {
            isVisible = content.isEditable
            setTitle(R.string.doc_viewer_add_paragraph)
        }
        binding.toolbar.menu.findItem(R.id.action_use_theme_colors)?.apply {
            isVisible = true
            isChecked = useThemeColors
        }
        binding.recyclerView.isVisible = true
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        refreshWordAdapter(content)
    }

    private fun refreshWordAdapter(content: DocumentContent.Word) {
        binding.recyclerView.adapter = WordBlockAdapter(
            blocks = content.blocks,
            textSizeSp = wordTextScaleSp,
            query = searchQuery,
            useThemeColors = useThemeColors,
            onBlockClick = { pos ->
                if (!content.isEditable) return@WordBlockAdapter
                val block = content.blocks.getOrNull(pos) ?: return@WordBlockAdapter
                val currentText = when (block) {
                    is WordBlock.Heading -> block.runs.joinToString("") { it.text }
                    is WordBlock.Paragraph -> block.runs.joinToString("") { it.text }
                    is WordBlock.Bullet -> block.runs.joinToString("") { it.text }
                    else -> return@WordBlockAdapter
                }
                showEditTextDialog(getString(R.string.doc_viewer_edit_paragraph), currentText) { updated ->
                    val newBlock = when (block) {
                        is WordBlock.Heading -> block.copy(runs = listOf(TextRun(updated, bold = true)))
                        is WordBlock.Paragraph -> block.copy(runs = listOf(TextRun(updated)))
                        is WordBlock.Bullet -> block.copy(runs = listOf(TextRun(updated)))
                        else -> block
                    }
                    content.blocks[pos] = newBlock
                    setUnsaved(true)
                    refreshWordAdapter(content)
                }
            }
        )
    }

    private fun bindPresentation(content: DocumentContent.Presentation) {
        val slides = content.slides
        binding.toolbar.subtitle = "${content.formatBadge} · ${slides.size} slides"
        binding.toolbar.menu.findItem(R.id.action_text_size)?.isVisible = false
        binding.toolbar.menu.findItem(R.id.action_add_item)?.isVisible = false
        binding.toolbar.menu.findItem(R.id.action_use_theme_colors)?.apply {
            isVisible = true
            isChecked = useThemeColors
        }

        binding.presentationContainer.isVisible = true
        refreshPresentationAdapter(content)

        if (slides.isNotEmpty()) {
            binding.pagePillCard.isVisible = true
            fun updateSlideState(pos: Int) {
                updatePagePill(pos + 1, slides.size)
                val notes = slides.getOrNull(pos)?.notes
                binding.slideNotesCard.isVisible = !notes.isNullOrBlank() || content.isEditable
                binding.slideNotesText.text = notes ?: getString(R.string.doc_viewer_edit_notes)
                binding.slideNotesCard.setOnClickListener {
                    if (!content.isEditable) return@setOnClickListener
                    val slide = slides.getOrNull(pos) ?: return@setOnClickListener
                    showEditTextDialog(getString(R.string.doc_viewer_edit_notes), slide.notes.orEmpty()) { updated ->
                        slide.notes = updated.ifBlank { null }
                        setUnsaved(true)
                        updateSlideState(pos)
                    }
                }
            }
            updateSlideState(0)
            binding.slideViewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    updateSlideState(position)
                }
            })
            binding.pagePillCard.setOnClickListener {
                showJumpDialog(slides.size, getString(R.string.doc_viewer_jump_slide)) { slide ->
                    binding.slideViewPager.setCurrentItem((slide - 1).coerceIn(0, slides.size - 1), true)
                }
            }
        }
    }

    private fun refreshPresentationAdapter(content: DocumentContent.Presentation) {
        val currentItem = binding.slideViewPager.currentItem
        binding.slideViewPager.adapter = SlideDeckAdapter(content.slides, searchQuery, useThemeColors) { slideIdx, elIdx ->
            if (!content.isEditable) return@SlideDeckAdapter
            val slide = content.slides.getOrNull(slideIdx) ?: return@SlideDeckAdapter
            val box = slide.elements.getOrNull(elIdx) as? SlideElement.TextBox ?: return@SlideDeckAdapter
            val current = box.paragraphs.joinToString("\n") { p -> p.joinToString("") { it.text } }
            showEditTextDialog(getString(R.string.doc_viewer_edit_paragraph), current) { updated ->
                val newParas = updated.split('\n').map { line ->
                    mutableListOf(TextRun(line))
                }.toMutableList()
                slide.elements[elIdx] = box.copy(paragraphs = newParas)
                setUnsaved(true)
                refreshPresentationAdapter(content)
            }
        }
        binding.slideViewPager.setCurrentItem(currentItem, false)
    }

    private fun showEditTextDialog(
        title: String,
        initialValue: String,
        neutralCopyValue: String? = null,
        onSave: (String) -> Unit
    ) {
        val ctx = requireContext()
        val dp = ctx.resources.displayMetrics.density
        val til = TextInputLayout(ctx).apply {
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), 0)
        }
        val edit = TextInputEditText(til.context).apply {
            setText(initialValue)
            setSelection(initialValue.length)
        }
        til.addView(edit)

        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setView(til)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onSave(edit.text?.toString().orEmpty())
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (!neutralCopyValue.isNullOrEmpty()) {
            builder.setNeutralButton(android.R.string.copy) { _, _ ->
                clipboardManager.copyText(neutralCopyValue, ctx)
            }
        }
        builder.show()
    }

    private fun applySearchQuery(query: String) {
        searchQuery = query
        val content = loadedContent ?: return
        when (content) {
            is DocumentContent.Spreadsheet -> {
                content.sheets.getOrNull(activeSheetIndex)?.let { refreshSpreadsheetAdapter(it) }
            }
            is DocumentContent.Word -> refreshWordAdapter(content)
            is DocumentContent.Presentation -> {
                refreshPresentationAdapter(content)
                if (query.isNotEmpty()) {
                    val matchIndex = content.slides.indexOfFirst { slide ->
                        (slide.title?.contains(query, ignoreCase = true) == true) ||
                            (slide.notes?.contains(query, ignoreCase = true) == true) ||
                            slide.elements.any { el ->
                                when (el) {
                                    is SlideElement.TextBox -> el.paragraphs.flatten().any {
                                        it.text.contains(query, ignoreCase = true)
                                    }
                                    is SlideElement.Table -> el.rows.flatten().any {
                                        it.contains(query, ignoreCase = true)
                                    }
                                    is SlideElement.Image -> false
                                }
                            }
                    }
                    if (matchIndex >= 0) binding.slideViewPager.setCurrentItem(matchIndex, true)
                }
            }
            is DocumentContent.Pdf -> Unit
        }
    }

    private fun showTextSizeDialog() {
        val labels = arrayOf("Small (13sp)", "Normal (15sp)", "Large (18sp)", "Extra Large (21sp)")
        val sizes = floatArrayOf(13f, 15f, 18f, 21f)
        val checked = sizes.indexOfFirst { it == wordTextScaleSp }.coerceAtLeast(1)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.doc_viewer_text_size)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                wordTextScaleSp = sizes[which]
                (loadedContent as? DocumentContent.Word)?.let { refreshWordAdapter(it) }
                dialog.dismiss()
            }
            .show()
    }

    private fun showJumpDialog(total: Int, title: String, onSelect: (Int) -> Unit) {
        val items = Array(total) { "${it + 1} / $total" }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setItems(items) { _, which -> onSelect(which + 1) }
            .show()
    }

    private fun updatePagePill(current: Int, total: Int) {
        binding.pagePillText.text = "$current / $total"
    }

    private fun openExternally() {
        val uri = args.intent.data ?: return
        val mime = args.intent.type ?: MimeType.ANY.value
        val chooser = Intent.createChooser(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            getString(R.string.doc_viewer_open_with)
        )
        startActivitySafe(chooser)
    }

    private fun resolveDisplayName(path: Path?, uri: Uri?): String {
        if (path != null) return path.fileName?.toString().orEmpty().ifBlank { "Document" }
        if (uri != null) {
            runCatching {
                requireContext().contentResolver.query(
                    uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) return c.getString(0)
                }
            }
            return uri.lastPathSegment?.substringAfterLast('/') ?: "Document"
        }
        return "Document"
    }

    override fun onDestroyView() {
        super.onDestroyView()
        runCatching { pdfRenderer?.close() }
        runCatching { pdfPfd?.close() }
        pdfRenderer = null
        pdfPfd = null
        runCatching { tempFile?.delete() }
        tempFile = null
    }

    private class PdfPageAdapter(
        private val renderer: PdfRenderer
    ) : RecyclerView.Adapter<PdfPageAdapter.VH>() {
        private val cache = object : LruCache<Int, Bitmap>(16 * 1024 * 1024) {
            override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
        }

        class VH(val imageView: ImageView, val container: MaterialCardView) : RecyclerView.ViewHolder(container)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            val card = MaterialCardView(ctx).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = (10 * dp).toInt()
                    setMargins(m, m / 2, m, m / 2)
                }
                radius = 12 * dp
                cardElevation = 2 * dp
                setCardBackgroundColor(Color.WHITE)
            }
            val iv = ImageView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            card.addView(iv)
            return VH(iv, card)
        }

        override fun getItemCount(): Int = renderer.pageCount

        override fun onBindViewHolder(holder: VH, position: Int) {
            val cached = cache.get(position)
            if (cached != null && !cached.isRecycled) {
                holder.imageView.setImageBitmap(cached)
                return
            }
            val widthPx = holder.itemView.context.resources.displayMetrics.widthPixels.coerceAtLeast(720)
            val bmp = synchronized(renderer) {
                renderer.openPage(position).use { page ->
                    val targetW = (widthPx * 1.5f).toInt().coerceAtMost(2400)
                    val targetH = ((targetW.toFloat() / page.width.coerceAtLeast(1)) * page.height).toInt()
                        .coerceAtLeast(1)
                    Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888).apply {
                        Canvas(this).drawColor(Color.WHITE)
                        page.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            }
            cache.put(position, bmp)
            holder.imageView.setImageBitmap(bmp)
        }
    }

    private class SpreadsheetAdapter(
        sheet: SpreadsheetSheet,
        query: String,
        private val onCellClick: (rowIndex: Int, colIndex: Int, currentValue: String) -> Unit
    ) : RecyclerView.Adapter<SpreadsheetAdapter.VH>() {
        private val colCount = sheet.columnCount.coerceAtLeast(1)
        private val colWidthsPx: IntArray
        private val displayRows: List<Pair<Int, List<String>>>

        init {
            val filtered = if (query.isBlank()) {
                sheet.rows.mapIndexed { idx, row -> idx to row }
            } else {
                sheet.rows.mapIndexedNotNull { idx, row ->
                    if (idx == 0 || row.any { it.contains(query, ignoreCase = true) }) {
                        idx to row
                    } else null
                }
            }
            displayRows = filtered
            colWidthsPx = IntArray(colCount) { col ->
                val maxChars = filtered.take(100).maxOfOrNull { (_, r) ->
                    r.getOrNull(col)?.length ?: 0
                } ?: 6
                (maxChars.coerceIn(6, 28) * 9 + 24)
            }
        }

        class VH(val rowLayout: LinearLayout) : RecyclerView.ViewHolder(rowLayout)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            return VH(row)
        }

        override fun getItemCount(): Int = displayRows.size + 1

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ctx = holder.itemView.context
            val dp = ctx.resources.displayMetrics.density
            val rowLayout = holder.rowLayout
            rowLayout.removeAllViews()

            val isHeader = position == 0
            val bgColor = when {
                isHeader -> ctx.getColorByAttr(com.google.android.material.R.attr.colorPrimaryContainer)
                position % 2 == 0 -> ctx.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainerLow)
                else -> ctx.getColorByAttr(com.google.android.material.R.attr.colorSurface)
            }
            val fgColor = if (isHeader) {
                ctx.getColorByAttr(com.google.android.material.R.attr.colorOnPrimaryContainer)
            } else {
                ctx.getColorByAttr(com.google.android.material.R.attr.colorOnSurface)
            }
            rowLayout.setBackgroundColor(bgColor)

            val rowIndex = if (isHeader) -1 else displayRows[position - 1].first
            val rowNumText = if (isHeader) "#" else (rowIndex + 1).toString()
            rowLayout.addView(makeCell(ctx, dp, rowNumText, (48 * dp).toInt(), fgColor, isHeader, false))

            val rowValues = if (isHeader) null else displayRows[position - 1].second
            for (c in 0 until colCount) {
                val cellText = if (isHeader) columnLabel(c) else rowValues?.getOrNull(c).orEmpty()
                val widthPx = (colWidthsPx[c] * dp).toInt()
                val tv = makeCell(ctx, dp, cellText, widthPx, fgColor, isHeader, !isHeader)
                if (!isHeader) {
                    tv.setOnClickListener { onCellClick(rowIndex, c, cellText) }
                }
                rowLayout.addView(tv)
            }
        }

        private fun makeCell(
            ctx: android.content.Context,
            dp: Float,
            text: String,
            widthPx: Int,
            textColor: Int,
            bold: Boolean,
            singleLineEllipsize: Boolean
        ): TextView = TextView(ctx).apply {
            this.text = text
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            if (bold) setTypeface(null, Typeface.BOLD)
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (singleLineEllipsize) {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        }

        private fun columnLabel(index: Int): String {
            var n = index
            val sb = StringBuilder()
            while (n >= 0) {
                sb.insert(0, ('A' + (n % 26)))
                n = n / 26 - 1
            }
            return sb.toString()
        }
    }

    private class WordBlockAdapter(
        private val blocks: List<WordBlock>,
        private val textSizeSp: Float,
        private val query: String,
        private val useThemeColors: Boolean,
        private val onBlockClick: (Int) -> Unit
    ) : RecyclerView.Adapter<WordBlockAdapter.VH>() {

        class VH(val container: LinearLayout) : RecyclerView.ViewHolder(container)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setPadding((18 * dp).toInt(), (6 * dp).toInt(), (18 * dp).toInt(), (6 * dp).toInt())
            }
            return VH(box)
        }

        override fun getItemCount(): Int = blocks.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ctx = holder.itemView.context
            val dp = ctx.resources.displayMetrics.density
            val box = holder.container
            box.removeAllViews()
            val highlightColor = ctx.getColorByAttr(com.google.android.material.R.attr.colorTertiaryContainer)

            when (val block = blocks[position]) {
                is WordBlock.Heading -> {
                    val tv = TextView(ctx).apply {
                        text = buildSpanned(block.runs, query, highlightColor, useThemeColors)
                        setTextColor(ctx.getColorByAttr(com.google.android.material.R.attr.colorOnSurface))
                        val scale = when (block.level) {
                            1 -> 1.45f
                            2 -> 1.3f
                            3 -> 1.15f
                            else -> 1.05f
                        }
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp * scale)
                        setTypeface(null, Typeface.BOLD)
                        setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
                        setOnClickListener { onBlockClick(position) }
                    }
                    box.addView(tv)
                }
                is WordBlock.Paragraph -> {
                    val tv = TextView(ctx).apply {
                        text = buildSpanned(block.runs, query, highlightColor, useThemeColors)
                        setTextColor(ctx.getColorByAttr(com.google.android.material.R.attr.colorOnSurface))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                        setLineSpacing(0f, 1.35f)
                        setOnClickListener { onBlockClick(position) }
                    }
                    box.addView(tv)
                }
                is WordBlock.Bullet -> {
                    val indent = (block.level * 16 * dp).toInt()
                    val prefixed = listOf(TextRun("•  ", bold = true)) + block.runs
                    val tv = TextView(ctx).apply {
                        text = buildSpanned(prefixed, query, highlightColor, useThemeColors)
                        setTextColor(ctx.getColorByAttr(com.google.android.material.R.attr.colorOnSurface))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                        setLineSpacing(0f, 1.3f)
                        setPadding(indent, 0, 0, 0)
                        setOnClickListener { onBlockClick(position) }
                    }
                    box.addView(tv)
                }
                is WordBlock.Table -> {
                    val card = MaterialCardView(ctx).apply {
                        radius = 12 * dp
                        cardElevation = 0f
                        setCardBackgroundColor(ctx.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainer))
                    }
                    val scroll = HorizontalScrollView(ctx)
                    scroll.addView(buildTableView(ctx, dp, block.rows, textSizeSp - 1f))
                    card.addView(scroll)
                    box.addView(card)
                }
                is WordBlock.Image -> {
                    val bmp = BitmapFactory.decodeByteArray(block.bytes, 0, block.bytes.size) ?: return
                    val iv = ImageView(ctx).apply {
                        setImageBitmap(bmp)
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    }
                    box.addView(iv)
                }
            }
        }
    }

    private class SlideDeckAdapter(
        private val slides: List<PresentationSlide>,
        private val query: String,
        private val useThemeColors: Boolean,
        private val onTextBoxClick: (slideIdx: Int, elementIdx: Int) -> Unit
    ) : RecyclerView.Adapter<SlideDeckAdapter.VH>() {

        class VH(val card: MaterialCardView, val contentLayout: LinearLayout) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            val outer = MaterialCardView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                val m = (16 * dp).toInt()
                (layoutParams as? ViewGroup.MarginLayoutParams)?.setMargins(m, m, m, m)
                radius = 20 * dp
                cardElevation = 2 * dp
                setCardBackgroundColor(ctx.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainer))
            }
            val scroll = android.widget.ScrollView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                isFillViewport = true
            }
            val content = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((20 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt(), (24 * dp).toInt())
            }
            scroll.addView(content)
            outer.addView(scroll)
            return VH(outer, content)
        }

        override fun getItemCount(): Int = slides.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ctx = holder.itemView.context
            val dp = ctx.resources.displayMetrics.density
            val layout = holder.contentLayout
            layout.removeAllViews()
            val slide = slides[position]
            val highlightColor = ctx.getColorByAttr(com.google.android.material.R.attr.colorTertiaryContainer)

            slide.elements.forEachIndexed { elIdx, element ->
                when (element) {
                    is SlideElement.TextBox -> {
                        val boxContainer = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setOnClickListener { onTextBoxClick(position, elIdx) }
                        }
                        for (para in element.paragraphs) {
                            val tv = TextView(ctx).apply {
                                text = buildSpanned(para, query, highlightColor, useThemeColors)
                                setTextColor(ctx.getColorByAttr(com.google.android.material.R.attr.colorOnSurface))
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (element.isTitle) 20f else 15f)
                                if (element.isTitle) setTypeface(null, Typeface.BOLD)
                                setLineSpacing(0f, 1.3f)
                                setPadding(0, (4 * dp).toInt(), 0, (6 * dp).toInt())
                            }
                            boxContainer.addView(tv)
                        }
                        layout.addView(boxContainer)
                    }
                    is SlideElement.Table -> {
                        val scroll = HorizontalScrollView(ctx)
                        scroll.addView(buildTableView(ctx, dp, element.rows, 13f))
                        layout.addView(scroll)
                    }
                    is SlideElement.Image -> {
                        val bmp = BitmapFactory.decodeByteArray(element.bytes, 0, element.bytes.size)
                            ?: return@forEachIndexed
                        val iv = ImageView(ctx).apply {
                            setImageBitmap(bmp)
                            adjustViewBounds = true
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply {
                                topMargin = (8 * dp).toInt()
                                bottomMargin = (8 * dp).toInt()
                            }
                        }
                        layout.addView(iv)
                    }
                }
            }
        }
    }

    @Parcelize
    class Args(val intent: Intent) : ParcelableArgs

    companion object {
        private fun buildSpanned(
            runs: List<TextRun>,
            query: String,
            highlightColor: Int,
            useThemeColors: Boolean
        ): CharSequence {
            val ssb = SpannableStringBuilder()
            for (run in runs) {
                val start = ssb.length
                ssb.append(run.text)
                val end = ssb.length
                if (run.bold && run.italic) {
                    ssb.setSpan(StyleSpan(Typeface.BOLD_ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else if (run.bold) {
                    ssb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else if (run.italic) {
                    ssb.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (run.underline) {
                    ssb.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (!useThemeColors && run.colorRgb != null) {
                    ssb.setSpan(ForegroundColorSpan(run.colorRgb), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (query.isNotEmpty()) {
                val full = ssb.toString()
                var idx = full.indexOf(query, ignoreCase = true)
                while (idx >= 0) {
                    ssb.setSpan(
                        BackgroundColorSpan(highlightColor),
                        idx,
                        idx + query.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    idx = full.indexOf(query, idx + query.length, ignoreCase = true)
                }
            }
            return ssb
        }

        private fun buildTableView(
            ctx: android.content.Context,
            dp: Float,
            rows: List<List<String>>,
            textSizeSp: Float
        ): TableLayout {
            val table = TableLayout(ctx).apply {
                setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
            }
            rows.forEachIndexed { rIdx, row ->
                val tr = TableRow(ctx)
                if (rIdx == 0) {
                    tr.setBackgroundColor(ctx.getColorByAttr(com.google.android.material.R.attr.colorPrimaryContainer))
                }
                for (cell in row) {
                    val tv = TextView(ctx).apply {
                        text = cell
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                        if (rIdx == 0) {
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(ctx.getColorByAttr(com.google.android.material.R.attr.colorOnPrimaryContainer))
                        } else {
                            setTextColor(ctx.getColorByAttr(com.google.android.material.R.attr.colorOnSurface))
                        }
                        setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
                    }
                    tr.addView(tv)
                }
                table.addView(tr)
            }
            return table
        }
    }
}
