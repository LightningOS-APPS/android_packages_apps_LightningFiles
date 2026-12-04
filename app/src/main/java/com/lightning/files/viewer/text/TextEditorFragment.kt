/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.viewer.text

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.SubMenu
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lightning.files.R
import com.lightning.files.databinding.TextEditorFragmentBinding
import com.lightning.files.file.asFileSize
import com.lightning.files.file.asMimeTypeOrNull
import com.lightning.files.file.fileProviderUri
import com.lightning.files.settings.Settings
import com.lightning.files.util.ActionState
import com.lightning.files.util.DataState
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.addOnBackPressedCallback
import com.lightning.files.util.args
import com.lightning.files.util.createViewIntent
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.extraPath
import com.lightning.files.util.fadeInUnsafe
import com.lightning.files.util.fadeOutUnsafe
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.isReady
import com.lightning.files.util.showToast
import com.lightning.files.util.startActivitySafe
import com.lightning.files.util.valueCompat
import com.lightning.files.util.viewModels
import com.lightning.files.util.withChooser
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.PublishSearchResultEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.widget.EditorSearcher
import java8.nio.file.Path
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import java.nio.charset.Charset

class TextEditorFragment : Fragment(), ConfirmReloadDialogFragment.Listener,
    ConfirmCloseDialogFragment.Listener {
    private val args by args<Args>()
    private lateinit var argsFile: Path

    private lateinit var binding: TextEditorFragmentBinding
    private lateinit var menuBinding: MenuBinding

    private val viewModel by viewModels { { TextEditorViewModel(argsFile) } }

    private lateinit var onBackPressedCallback: OnBackPressedCallback

    private var isSettingText = false
    private var isTooLargeDialogShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setHasOptionsMenu(true)

        lifecycleScope.launchWhenStarted {
            onBackPressedCallback = object : OnBackPressedCallback(false) {
                override fun handleOnBackPressed() {
                    ConfirmCloseDialogFragment.show(this@TextEditorFragment)
                }
            }
            launch {
                viewModel.isTextChanged.collect {
                    onBackPressedCallback.isEnabled = viewModel.isTextChanged.value
                }
            }
            addOnBackPressedCallback(onBackPressedCallback)

            launch { viewModel.encoding.collect { onEncodingChanged(it) } }
            launch { viewModel.lineEnding.collect { updateLineEndingBadge(it) } }
            launch { viewModel.textState.collect { onTextStateChanged(it) } }
            launch { viewModel.isTextChanged.collect { onIsTextChangedChanged(it) } }
            launch { viewModel.writeFileState.collect { onWriteFileStateChanged(it) } }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        TextEditorFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val argsFile = args.intent.extraPath
        if (argsFile == null) {
            finish()
            return
        }
        this.argsFile = argsFile

        val activity = requireActivity() as AppCompatActivity
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        activity.lifecycleScope.launchWhenCreated {
            activity.setSupportActionBar(binding.toolbar)
            activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        }

        setupCodeEditor()
        setupFindReplaceBar()
        setupBottomChrome()
        setupInsets()
        updateTitle()
    }

    private fun setupCodeEditor() {
        val context = requireContext()
        val editor = binding.codeEditor
        editor.colorScheme = Material3EditorColorScheme(context)
        editor.isHighlightCurrentLine = true
        editor.isLineNumberEnabled = Settings.TEXT_EDITOR_LINE_NUMBERS.valueCompat
        editor.isWordwrap = Settings.TEXT_EDITOR_WORD_WRAP.valueCompat
        editor.setTextSize(Settings.TEXT_EDITOR_FONT_SIZE.valueCompat.toFloat())
        applyTypeface(Settings.TEXT_EDITOR_MONOSPACE.valueCompat)

        binding.symbolInputView.apply {
            textColor = context.getColorByAttr(com.google.android.material.R.attr.colorOnSurface)
            for (symbol in ACCESSORY_SYMBOLS) {
                addSymbols(arrayOf(symbol.first), arrayOf(symbol.second))
            }
            bindEditor(editor)
        }

        editor.subscribeEvent(ContentChangeEvent::class.java) { _, _ ->
            if (!isSettingText && viewModel.textState.value is DataState.Success) {
                viewModel.isTextChanged.value = true
            }
            updateUndoRedoButtons()
            updateStatusStrip()
        }
        editor.subscribeEvent(SelectionChangeEvent::class.java) { _, _ ->
            updateStatusStrip()
        }
        editor.subscribeEvent(PublishSearchResultEvent::class.java) { _, _ ->
            updateMatchCounter()
        }
    }

    private fun setupFindReplaceBar() {
        binding.findEdit.doAfterTextChanged { runSearch() }
        binding.findEdit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                binding.codeEditor.searcher.gotoNext()
                updateMatchCounter()
                true
            } else {
                false
            }
        }
        binding.caseSensitiveButton.addOnCheckedChangeListener { _, _ -> runSearch() }
        binding.prevMatchButton.setOnClickListener {
            binding.codeEditor.searcher.gotoPrevious()
            updateMatchCounter()
        }
        binding.nextMatchButton.setOnClickListener {
            binding.codeEditor.searcher.gotoNext()
            updateMatchCounter()
        }
        binding.replaceButton.setOnClickListener {
            if (!binding.codeEditor.isEditable) return@setOnClickListener
            val replacement = binding.replaceEdit.text?.toString().orEmpty()
            binding.codeEditor.searcher.replaceCurrentMatch(replacement)
            updateMatchCounter()
        }
        binding.replaceAllButton.setOnClickListener {
            if (!binding.codeEditor.isEditable) return@setOnClickListener
            val replacement = binding.replaceEdit.text?.toString().orEmpty()
            binding.codeEditor.searcher.replaceAll(replacement)
            updateMatchCounter()
        }
        binding.closeFindButton.setOnClickListener {
            binding.codeEditor.searcher.stopSearch()
            binding.findReplaceCard.isVisible = false
            updateMatchCounter()
        }
    }

    private fun runSearch() {
        val query = binding.findEdit.text?.toString().orEmpty()
        val searcher = binding.codeEditor.searcher
        if (query.isEmpty()) {
            searcher.stopSearch()
            binding.matchCountText.text = ""
        } else {
            val ignoreCase = !binding.caseSensitiveButton.isChecked
            searcher.search(query, EditorSearcher.SearchOptions(ignoreCase, false))
            updateMatchCounter()
        }
    }

    private fun updateMatchCounter() {
        val searcher = binding.codeEditor.searcher
        val query = binding.findEdit.text?.toString().orEmpty()
        if (query.isEmpty() || !searcher.hasQuery()) {
            binding.matchCountText.text = ""
            return
        }
        val total = searcher.matchedPositionCount
        val current = if (total > 0) (searcher.currentMatchedPositionIndex + 1).coerceAtLeast(1) else 0
        binding.matchCountText.text = "$current/$total"
    }

    private fun setupBottomChrome() {
        binding.lnColText.setOnClickListener { showJumpToLineDialog() }
        binding.encodingBadge.setOnClickListener { showEncodingPickerDialog() }

        binding.undoButton.setOnClickListener {
            binding.codeEditor.undo()
            updateUndoRedoButtons()
        }
        binding.redoButton.setOnClickListener {
            binding.codeEditor.redo()
            updateUndoRedoButtons()
        }
        binding.imeUndoButton.setOnClickListener {
            binding.codeEditor.undo()
            updateUndoRedoButtons()
        }
        binding.imeRedoButton.setOnClickListener {
            binding.codeEditor.redo()
            updateUndoRedoButtons()
        }
        binding.findButton.setOnClickListener {
            val show = !binding.findReplaceCard.isVisible
            binding.findReplaceCard.isVisible = show
            if (show) {
                binding.findEdit.requestFocus()
            } else {
                binding.codeEditor.searcher.stopSearch()
            }
        }
        binding.lockButton.setOnClickListener {
            val newEditable = !binding.codeEditor.isEditable
            binding.codeEditor.isEditable = newEditable
            updateReadOnlyUi()
        }
        binding.savePillButton.setOnClickListener { save() }
        binding.imeSaveButton.setOnClickListener { save() }

        updateUndoRedoButtons()
        updateReadOnlyUi()
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val isImeVisible = insets.isVisible(WindowInsetsCompat.Type.ime()) && ime.bottom > sysBars.bottom

            binding.toolbar.updatePadding(top = sysBars.top)
            binding.rootContainer.updatePadding(
                left = sysBars.left,
                right = sysBars.right,
                bottom = if (isImeVisible) ime.bottom else sysBars.bottom
            )
            binding.bottomChromeContainer.isVisible = !isImeVisible
            binding.imeAccessoryBar.isVisible = isImeVisible && binding.codeEditor.isEditable
            insets
        }
    }

    override fun onDestroyView() {
        binding.codeEditor.release()
        super.onDestroyView()
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        menuBinding = MenuBinding.inflate(menu, inflater)
    }

    override fun onPrepareOptionsMenu(menu: Menu) {
        super.onPrepareOptionsMenu(menu)
        updateEncodingMenuItems()
        updateEditorOptionMenuItems()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        when (item.itemId) {
            R.id.action_reload -> {
                onReload()
                true
            }
            R.id.action_word_wrap -> {
                val next = !Settings.TEXT_EDITOR_WORD_WRAP.valueCompat
                Settings.TEXT_EDITOR_WORD_WRAP.putValue(next)
                binding.codeEditor.isWordwrap = next
                item.isChecked = next
                true
            }
            R.id.action_line_numbers -> {
                val next = !Settings.TEXT_EDITOR_LINE_NUMBERS.valueCompat
                Settings.TEXT_EDITOR_LINE_NUMBERS.putValue(next)
                binding.codeEditor.isLineNumberEnabled = next
                item.isChecked = next
                true
            }
            R.id.action_monospace -> {
                val next = !Settings.TEXT_EDITOR_MONOSPACE.valueCompat
                Settings.TEXT_EDITOR_MONOSPACE.putValue(next)
                applyTypeface(next)
                item.isChecked = next
                true
            }
            R.id.action_font_size_decrease -> {
                adjustFontSize(-2)
                true
            }
            R.id.action_font_size_increase -> {
                adjustFontSize(2)
                true
            }
            R.id.action_jump_to_line -> {
                showJumpToLineDialog()
                true
            }
            Menu.FIRST -> {
                viewModel.encoding.value = Charset.forName(item.titleCondensed!!.toString())
                true
            }
            else -> super.onOptionsItemSelected(item)
        }

    private fun applyTypeface(monospace: Boolean) {
        val typeface = if (monospace) Typeface.MONOSPACE else Typeface.SANS_SERIF
        binding.codeEditor.typefaceText = typeface
        binding.codeEditor.typefaceLineNumber = typeface
    }

    private fun adjustFontSize(delta: Int) {
        val next = (Settings.TEXT_EDITOR_FONT_SIZE.valueCompat + delta).coerceIn(10, 28)
        Settings.TEXT_EDITOR_FONT_SIZE.putValue(next)
        binding.codeEditor.setTextSize(next.toFloat())
    }

    private fun showJumpToLineDialog() {
        val lineCount = binding.codeEditor.text.lineCount.coerceAtLeast(1)
        val context = requireContext()
        val pad = context.dpToDimensionPixelSize(20)
        val container = FrameLayout(context).apply { setPadding(pad, pad / 2, pad, 0) }
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.text_editor_jump_to_line_hint, lineCount)
        }
        container.addView(input)
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.text_editor_jump_to_line)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val target = input.text?.toString()?.toIntOrNull() ?: return@setPositiveButton
                val clamped = target.coerceIn(1, lineCount)
                binding.codeEditor.jumpToLine(clamped - 1)
                updateStatusStrip()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showEncodingPickerDialog() {
        val charsets = Charset.availableCharsets().values.toList()
        val names = charsets.map { it.displayName() }.toTypedArray()
        val currentIdx = charsets.indexOfFirst { it.name() == viewModel.encoding.value.name() }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.text_editor_encoding)
            .setSingleChoiceItems(names, currentIdx) { dialog, which ->
                viewModel.encoding.value = charsets[which]
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun onSupportNavigateUp(): Boolean {
        if (onBackPressedCallback.isEnabled) {
            onBackPressedCallback.handleOnBackPressed()
            return true
        }
        return false
    }

    override fun finish() {
        requireActivity().finish()
    }

    private fun onEncodingChanged(encoding: Charset) {
        binding.encodingBadge.text = encoding.displayName()
        updateEncodingMenuItems()
    }

    private fun updateLineEndingBadge(ending: LineEnding) {
        binding.lineEndingBadge.text = ending.label
    }

    private fun updateEncodingMenuItems() {
        if (!this::menuBinding.isInitialized) return
        val charsetName = viewModel.encoding.value.name()
        menuBinding.encodingSubMenu.children
            .find { it.titleCondensed == charsetName }
            ?.isChecked = true
    }

    private fun updateEditorOptionMenuItems() {
        if (!this::menuBinding.isInitialized) return
        menuBinding.wordWrapItem.isChecked = Settings.TEXT_EDITOR_WORD_WRAP.valueCompat
        menuBinding.lineNumbersItem.isChecked = Settings.TEXT_EDITOR_LINE_NUMBERS.valueCompat
        menuBinding.monospaceItem.isChecked = Settings.TEXT_EDITOR_MONOSPACE.valueCompat
    }

    private fun onTextStateChanged(state: DataState<LoadedTextInfo>) {
        updateTitle()
        when (state) {
            is DataState.Loading -> {
                binding.progress.fadeInUnsafe()
                binding.errorText.fadeOutUnsafe()
                binding.editorCard.fadeOutUnsafe()
                binding.warningBanner.isVisible = false
            }
            is DataState.Success -> {
                binding.progress.fadeOutUnsafe()
                binding.errorText.fadeOutUnsafe()
                binding.editorCard.fadeInUnsafe()
                val info = state.data

                val language = if (info.disableSyntaxHighlighting) {
                    EmptyLanguage()
                } else {
                    EditorLanguageFactory.create(
                        EditorLanguageFactory.detectKind(viewModel.file.value.fileName.toString())
                    )
                }
                binding.codeEditor.setEditorLanguage(language)

                if (info.isPreviewOnly) {
                    binding.warningBanner.isVisible = true
                    binding.warningBannerText.text = getString(
                        R.string.text_editor_preview_warning,
                        info.fileSize.asFileSize().formatHumanReadable(requireContext())
                    )
                } else if (info.isLargeFileWarning) {
                    binding.warningBanner.isVisible = true
                    binding.warningBannerText.text = getString(
                        R.string.text_editor_large_file_warning,
                        info.fileSize.asFileSize().formatHumanReadable(requireContext())
                    )
                } else {
                    binding.warningBanner.isVisible = false
                }

                if (!viewModel.isTextChanged.value) {
                    binding.codeEditor.isEditable = !info.isReadOnly
                    updateReadOnlyUi()
                    setText(info.text)
                }
                updateStatusStrip()
            }
            is DataState.Error -> {
                state.throwable.printStackTrace()
                binding.progress.fadeOutUnsafe()
                binding.editorCard.fadeOutUnsafe()
                binding.warningBanner.isVisible = false
                val tooLarge = state.throwable as? FileTooLargeException
                if (tooLarge != null) {
                    binding.errorText.fadeOutUnsafe()
                    showTooLargeDialog(tooLarge.fileSize)
                } else {
                    binding.errorText.fadeInUnsafe()
                    binding.errorText.text = state.throwable.toString()
                }
            }
        }
    }

    private fun showTooLargeDialog(fileSize: Long) {
        if (isTooLargeDialogShown) return
        isTooLargeDialogShown = true
        val sizeStr = fileSize.asFileSize().formatHumanReadable(requireContext())
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.text_editor_too_large_title)
            .setMessage(getString(R.string.text_editor_too_large_message, sizeStr))
            .setPositiveButton(R.string.text_editor_preview_first_mb) { _, _ ->
                isTooLargeDialogShown = false
                viewModel.loadPreviewFirstMb()
            }
            .setNeutralButton(R.string.text_editor_open_external) { _, _ ->
                isTooLargeDialogShown = false
                val mime = args.intent.type?.asMimeTypeOrNull()
                    ?: com.lightning.files.file.MimeType.TEXT_PLAIN
                startActivitySafe(
                    argsFile.fileProviderUri.createViewIntent(mime).withChooser()
                )
                finish()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                isTooLargeDialogShown = false
                finish()
            }
            .setCancelable(false)
            .show()
    }

    private fun setText(text: String) {
        if (binding.codeEditor.text.toString() != text) {
            isSettingText = true
            binding.codeEditor.setText(text)
            isSettingText = false
        }
        viewModel.isTextChanged.value = false
        updateUndoRedoButtons()
        updateStatusStrip()
    }

    private fun onIsTextChangedChanged(changed: Boolean) {
        updateTitle()
        updateSaveButtons()
    }

    private fun updateTitle() {
        val fileName = viewModel.file.value.fileName.toString()
        val changed = viewModel.isTextChanged.value
        val isReadOnly = this::binding.isInitialized && !binding.codeEditor.isEditable
        binding.toolbar.title = fileName
        binding.toolbar.subtitle = when {
            isReadOnly -> getString(R.string.text_editor_status_read_only)
            changed -> getString(R.string.text_editor_status_modified)
            else -> getString(R.string.text_editor_status_saved)
        }
        requireActivity().title = fileName
    }

    private fun updateReadOnlyUi() {
        val editable = binding.codeEditor.isEditable
        binding.lockButton.setImageResource(
            if (editable) R.drawable.lock_open_icon_24dp else R.drawable.lock_icon_white_24dp
        )
        binding.lockButton.alpha = if (editable) 1.0f else 0.7f
        updateSaveButtons()
        updateTitle()
    }

    private fun updateUndoRedoButtons() {
        val editor = binding.codeEditor
        val canUndo = editor.isEditable && editor.canUndo()
        val canRedo = editor.isEditable && editor.canRedo()
        binding.undoButton.isEnabled = canUndo
        binding.undoButton.alpha = if (canUndo) 1.0f else 0.35f
        binding.imeUndoButton.isEnabled = canUndo
        binding.imeUndoButton.alpha = if (canUndo) 1.0f else 0.35f
        binding.redoButton.isEnabled = canRedo
        binding.redoButton.alpha = if (canRedo) 1.0f else 0.35f
        binding.imeRedoButton.isEnabled = canRedo
        binding.imeRedoButton.alpha = if (canRedo) 1.0f else 0.35f
    }

    private fun updateStatusStrip() {
        val content = binding.codeEditor.text
        val cursor = binding.codeEditor.cursor
        val ln = cursor.leftLine + 1
        val col = cursor.leftColumn + 1
        binding.lnColText.text = getString(R.string.text_editor_status_ln_col_format, ln, col)

        val lineCount = content.lineCount
        val charCount = content.length
        val wordCount = if (charCount == 0) {
            0
        } else if (charCount <= 200_000) {
            var words = 0
            for (lineIndex in 0 until lineCount) {
                val lineText = content.getLineString(lineIndex)
                var inWord = false
                for (j in 0 until lineText.length) {
                    val ws = Character.isWhitespace(lineText[j])
                    if (ws) {
                        inWord = false
                    } else if (!inWord) {
                        words++
                        inWord = true
                    }
                }
            }
            words
        } else {
            // Fast approximation for multi-MB files on UI thread
            charCount / 5
        }
        binding.statsText.text = getString(
            R.string.text_editor_status_lines_words_chars_format,
            lineCount, wordCount, charCount
        )
    }

    private fun onReload() {
        if (viewModel.isTextChanged.value) {
            ConfirmReloadDialogFragment.show(this)
        } else {
            reload()
        }
    }

    override fun reload() {
        viewModel.isTextChanged.value = false
        viewModel.reload()
    }

    private fun save() {
        if (!viewModel.writeFileState.value.isReady || !binding.codeEditor.isEditable) {
            return
        }
        val text = binding.codeEditor.text.toString()
        viewModel.writeFile(argsFile, text, requireContext())
    }

    private fun onWriteFileStateChanged(state: ActionState<Pair<Path, String>, Unit>) {
        when (state) {
            is ActionState.Ready, is ActionState.Running -> updateSaveButtons()
            is ActionState.Success -> {
                showToast(R.string.text_editor_save_success)
                viewModel.finishWritingFile()
                viewModel.isTextChanged.value = false
                updateSaveButtons()
            }
            is ActionState.Error -> {
                viewModel.finishWritingFile()
                updateSaveButtons()
            }
        }
    }

    private fun updateSaveButtons() {
        val isReady = viewModel.writeFileState.value.isReady
        val isSaving = viewModel.writeFileState.value is ActionState.Running
        val editable = binding.codeEditor.isEditable
        val canSave = isReady && editable

        binding.savePillButton.isEnabled = canSave
        binding.imeSaveButton.isEnabled = canSave
        binding.imeSaveButton.alpha = if (canSave) 1.0f else 0.4f

        binding.saveProgress.isVisible = isSaving
        binding.savePillButton.text = if (isSaving) "" else getString(R.string.save)
        binding.savePillButton.icon = if (isSaving) null else {
            androidx.appcompat.content.res.AppCompatResources.getDrawable(
                requireContext(), R.drawable.save_icon_control_normal_24dp
            )
        }
    }

    @Parcelize
    class Args(val intent: Intent) : ParcelableArgs

    private class MenuBinding private constructor(
        val menu: Menu,
        val encodingSubMenu: SubMenu,
        val wordWrapItem: MenuItem,
        val lineNumbersItem: MenuItem,
        val monospaceItem: MenuItem
    ) {
        companion object {
            fun inflate(menu: Menu, inflater: MenuInflater): MenuBinding {
                inflater.inflate(R.menu.text_editor, menu)
                val encodingSubMenu = menu.findItem(R.id.action_encoding).subMenu!!
                for ((charsetName, charset) in Charset.availableCharsets()) {
                    // HACK: Use titleCondensed to store charset name.
                    encodingSubMenu.add(Menu.NONE, Menu.FIRST, Menu.NONE, charset.displayName())
                        .titleCondensed = charsetName
                }
                encodingSubMenu.setGroupCheckable(Menu.NONE, true, true)
                return MenuBinding(
                    menu,
                    encodingSubMenu,
                    menu.findItem(R.id.action_word_wrap),
                    menu.findItem(R.id.action_line_numbers),
                    menu.findItem(R.id.action_monospace)
                )
            }
        }
    }

    companion object {
        private val ACCESSORY_SYMBOLS = listOf(
            "Tab" to "\t",
            "{" to "{",
            "}" to "}",
            "(" to "(",
            ")" to ")",
            "[" to "[",
            "]" to "]",
            "=" to "=",
            ";" to ";",
            "/" to "/",
            "\"" to "\"",
            "'" to "'",
            "\\" to "\\",
            "_" to "_"
        )
    }
}
