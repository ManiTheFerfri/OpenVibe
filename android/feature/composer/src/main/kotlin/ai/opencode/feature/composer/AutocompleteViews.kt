package ai.opencode.feature.composer

import ai.opencode.core.motion.Motion
import ai.opencode.core.motion.MotionPhase
import ai.opencode.core.motion.MotionTransition
import ai.opencode.core.motion.MotionTunables
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeColors
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.svg.SvgDecoder
import coil3.svg.css
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

// MARK: - Panel

/** The panel's height above the composer bar (dp): its rows up to [ComposerAutocompleteTunables.maxRows] and the top inset; 0 when closed. */
fun autocompletePanelHeight(state: ComposerAutocompleteState): Float {
    if (!state.isOpen) return 0f
    val rows = min(state.rows.size.toDouble(), ComposerAutocompleteTunables.maxRows)
    return (rows * ComposerAutocompleteTunables.rowHeight + ComposerAutocompleteTunables.padding).toFloat()
}

/**
 * [autocompletePanelHeight] as drawn: it opens and closes on the panel springs and follows
 * filtering at once; a change while it is still opening finishes the open at the new height.
 * Under Reduce Motion it never moves; it waits out the fade.
 */
@Composable
fun rememberAutocompletePanelHeight(state: ComposerAutocompleteState): State<Float> {
    val reduceMotion = rememberReduceMotion()
    val height = remember { Animatable(0f) }
    val target = autocompletePanelHeight(state)
    LaunchedEffect(target, reduceMotion) {
        val spec: AnimationSpec<Float> = when {
            reduceMotion && target == 0f -> snap(delayMillis = Motion.millis(MotionTunables.reducedDuration.value))
            reduceMotion -> snap()
            target == 0f -> Motion.panelClose.animation(MotionPhase.Exit)
            height.targetValue == 0f || height.value != height.targetValue -> Motion.panelOpen.animation(MotionPhase.Enter)
            else -> snap()
        }
        height.animateTo(target, spec)
    }
    return remember { derivedStateOf { height.value.coerceAtLeast(0f) } }
}

/**
 * The autocomplete list in the composer surface's panel slot, [height] dp tall
 * ([rememberAutocompletePanelHeight]). The best match sits at the bottom, next to the text; the
 * list scrolls past [ComposerAutocompleteTunables.maxRows] rows.
 */
@Composable
fun ComposerAutocompletePanel(
    state: ComposerAutocompleteState,
    height: () -> Float,
    onSelectRow: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    var shown by remember { mutableStateOf(state) }
    if (state.isOpen) shown = state
    val suggestionsDescription = stringResource(R.string.composer_autocomplete_suggestions_description)
    Box(
        modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val heightPx = height().dp.roundToPx().coerceAtLeast(0)
                val placeable = measurable.measure(constraints.copy(minHeight = heightPx, maxHeight = heightPx))
                layout(placeable.width, heightPx) { placeable.place(0, 0) }
            }
            .semantics {
                isTraversalGroup = true
                contentDescription = suggestionsDescription
            }
            .testTag("composer-autocomplete-list"),
    ) {
        val transition = MotionTransition.micro(reduceMotion)
        AnimatedVisibility(
            visible = state.isOpen,
            modifier = Modifier.fillMaxSize(),
            enter = transition.enter,
            exit = transition.exit,
        ) {
            AutocompleteList(shown, isActive = state.isOpen, onSelectRow)
        }
    }
}

@Composable
private fun AutocompleteList(
    state: ComposerAutocompleteState,
    isActive: Boolean,
    onSelectRow: (String) -> Unit,
) {
    val listState = rememberLazyListState()
    val rows = state.rows

    val firstID = rows.firstOrNull()?.id
    var shownFirstID by remember { mutableStateOf(firstID) }
    if (shownFirstID != firstID) {
        listState.requestScrollToItem(0)
        shownFirstID = firstID
    }
    LaunchedEffect(state.selectedRowID) {
        if (state.userMovedSelection) revealRow(listState, rows.indexOfFirst { it.id == state.selectedRowID })
    }

    val pad = ComposerAutocompleteTunables.padding.dp
    val fade = ComposerAutocompleteTunables.edgeFade.dp
    LazyColumn(
        state = listState,
        reverseLayout = true,
        modifier = Modifier
            .fillMaxSize()
            .padding(start = pad, end = pad, top = pad)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val fadeTop = listState.canScrollForward
                val fadeBottom = listState.canScrollBackward
                if (!fadeTop && !fadeBottom) return@drawWithContent
                val stop = min(fade.toPx() / size.height, 0.5f)
                drawRect(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = if (fadeTop) 0f else 1f),
                        stop to Color.Black,
                        1f - stop to Color.Black,
                        1f to Color.Black.copy(alpha = if (fadeBottom) 0f else 1f),
                    ),
                    blendMode = BlendMode.DstIn,
                )
            },
    ) {
        items(rows, key = { it.id }) { item ->
            AutocompleteRow(
                item = item,
                isHighlighted = item.id == state.selectedRowID,
                isActive = isActive,
                onSelect = { onSelectRow(item.id) },
            )
        }
    }
}

/** Scrolls the least that brings the row at [index] fully into view. */
private suspend fun revealRow(listState: LazyListState, index: Int) {
    if (index < 0) return
    val info = listState.layoutInfo
    val row = info.visibleItemsInfo.firstOrNull { it.index == index }
    if (row == null) {
        listState.scrollToItem(index)
        return
    }
    val viewportEnd = info.viewportEndOffset - info.afterContentPadding
    if (row.offset < info.viewportStartOffset) {
        listState.scrollBy((row.offset - info.viewportStartOffset).toFloat())
    } else if (row.offset + row.size > viewportEnd) {
        listState.scrollBy((row.offset + row.size - viewportEnd).toFloat())
    }
}

// Like Rune's file_icons::file: special filenames win, then the longest dotted suffix.
internal fun mentionFileIcon(filename: String): String {
    val name = filename.lowercase()
    fileIconByName(name)?.let { return it }
    var suffix = name
    while (suffix.isNotEmpty()) {
        fileIconByExtension(suffix)?.let { return it }
        suffix = suffix.substringAfter('.', "")
    }
    return "document"
}

@Composable
private fun FileMentionIcon(filename: String) {
    val context = LocalContext.current
    val ink = if (OpenCodeTheme.colors.isDark) "white" else "black"
    val request = remember(context, filename, ink) {
        val icon = mentionFileIcon(filename)
        ImageRequest.Builder(context)
            .data("file:///android_asset/file-icons/$icon.svg")
            .css("svg { color: $ink; }")
            .decoderFactory(SvgDecoder.Factory())
            .build()
    }
    AsyncImage(request, contentDescription = null, modifier = Modifier.size(16.dp))
}

@Composable
private fun MentionIcon(item: AutocompleteItem) {
    val colors = OpenCodeTheme.colors
    when (item.kind) {
        AutocompleteItem.Kind.Skill -> Icon(painterResource(R.drawable.composer_mention_skill), null, tint = colors.text)
        AutocompleteItem.Kind.Agent -> Icon(painterResource(R.drawable.composer_mention_agent), null, tint = colors.syntaxType)
        AutocompleteItem.Kind.Session -> Icon(painterResource(R.drawable.composer_mention_session), null, tint = colors.text)
        AutocompleteItem.Kind.File -> {
            if (item.isFolder) {
                OpenCodeIcon(SFSymbol.Folder, contentDescription = null, size = 16.dp, tint = colors.syntaxNumber)
            } else {
                FileMentionIcon(item.title)
            }
        }
        AutocompleteItem.Kind.Command, AutocompleteItem.Kind.Empty -> Unit
    }
}

private val descriptionWhitespace = Regex("""\s+""")

@Composable
private fun AutocompleteRow(
    item: AutocompleteItem,
    isHighlighted: Boolean,
    isActive: Boolean,
    onSelect: () -> Unit,
) {
    val colors = OpenCodeTheme.colors
    val highlight = if (colors.isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.05f)
    val activatable = item.isSelectable && isActive
    val description = remember(item.payload) {
        val text = when (val payload = item.payload) {
            is AutocompleteItem.Payload.Skill -> payload.skill.description
            is AutocompleteItem.Payload.Agent -> payload.agent.description
            else -> null
        }
        text?.trim()?.replace(descriptionWhitespace, " ")?.ifEmpty { null }
    }
    val label = description ?: item.label
    val accessibilityLabel = item.accessibilityLabel
    Row(
        Modifier
            .fillMaxWidth()
            .height(ComposerAutocompleteTunables.rowHeight.dp)
            .background(if (isHighlighted) highlight else Color.Transparent, MaterialTheme.shapes.small)
            .clearAndSetSemantics {
                this[SemanticsProperties.ContentDescription] = listOfNotNull(accessibilityLabel, description)
                if (activatable) {
                    role = Role.Button
                    selected = isHighlighted
                    onClick { onSelect(); true }
                }
            }
            .clickable(enabled = activatable, interactionSource = null, indication = null, onClick = onSelect)
            .testTag("autocomplete-row-${item.id}")
            .padding(horizontal = ComposerAutocompleteTunables.rowInset.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MentionIcon(item)
        val title = when (item.kind) {
            AutocompleteItem.Kind.Skill, AutocompleteItem.Kind.Agent -> item.draftToken
            else -> item.title
        }
        TitleAndLabel(
            title = {
                Text(
                    title,
                    style = OpenCodeTextStyles.subheadline,
                    color = if (item.isSelectable) colors.text else colors.secondaryText,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            label = if (label.isEmpty()) null else ({
                Text(
                    label,
                    style = OpenCodeTextStyles.subheadline,
                    color = colors.secondaryText,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }),
            gap = 8.dp,
        )
    }
}

/**
 * Lays out [title] and [label] side by side on one line: the one with the narrower ideal width
 * is offered half the room first and takes what it needs; the other gets the rest. Either truncates
 * only past that.
 */
@Composable
private fun TitleAndLabel(
    title: @Composable () -> Unit,
    label: (@Composable () -> Unit)?,
    gap: androidx.compose.ui.unit.Dp,
) {
    androidx.compose.ui.layout.Layout(
        contents = listOf(title, label ?: {}),
    ) { (titles, labels), constraints ->
        val width = constraints.maxWidth
        val t = titles.first()
        val l = labels.firstOrNull()
        if (l == null) {
            val placeable = t.measure(constraints.copy(minWidth = 0))
            return@Layout layout(width, placeable.height) { placeable.placeRelative(0, 0) }
        }
        val room = (width - gap.roundToPx()).coerceAtLeast(0)
        val titleIdeal = t.maxIntrinsicWidth(Int.MAX_VALUE)
        val labelIdeal = l.maxIntrinsicWidth(Int.MAX_VALUE)
        val (titleWidth, labelWidth) = if (titleIdeal <= labelIdeal) {
            val first = minOf(titleIdeal, room / 2)
            first to minOf(labelIdeal, room - first)
        } else {
            val first = minOf(labelIdeal, room / 2)
            minOf(titleIdeal, room - first) to first
        }
        val tp = t.measure(androidx.compose.ui.unit.Constraints(maxWidth = titleWidth.coerceAtLeast(0)))
        val lp = l.measure(androidx.compose.ui.unit.Constraints(maxWidth = labelWidth.coerceAtLeast(0)))
        val height = maxOf(tp.height, lp.height)
        layout(width, height) {
            tp.placeRelative(0, (height - tp.height) / 2)
            lp.placeRelative(tp.width + gap.roundToPx(), (height - lp.height) / 2)
        }
    }
}

// MARK: - Inline mentions

/**
 * How the draft is drawn while Composer Autocomplete is on: the active trigger tinted and chosen
 * mentions coloured by kind.
 */
data class AutocompleteTextStyling(
    val text: String,
    val trigger: TextRange?,
    val triggerColor: Color,
    val mentions: List<AnnotatedString.Range<SpanStyle>>,
)

/**
 * Bridges the composer's text field with Composer Autocomplete.
 * - tints the active `@` or `/` trigger (`#9cc0ff` dark, system blue light);
 * - colours chosen mentions by kind ([outputTransformation] / [visualTransformation]);
 * - deletes a mention whole on a single backspace and confirms Return/Tab while the list is
 *   open ([inputTransformation] / [shouldChangeText]);
 * - handles hardware ↑/↓, Escape, Tab and Return ([handleKeyEvent]);
 * - reports the caret ([selectionDidChange] / [notifyCaretAfterEdit]).
 *
 * The text input wires it as described on each member; the session view configures it from the
 * reducer state with [configure].
 */
@Stable
class ComposerAutocompleteTextBridge {
    var isEnabled: Boolean by mutableStateOf(false)
    var isOpen: Boolean by mutableStateOf(false)
    var hasSelectableRow: Boolean by mutableStateOf(false)
    var activeTrigger: AutocompleteTrigger? by mutableStateOf(null)
    var chips: List<ComposerAutocompleteChip> by mutableStateOf(emptyList())
    var caretUTF16Offset: Int? = null

    var onMoveHighlight: ((Int) -> Unit)? = null
    var onConfirmSelection: (() -> Unit)? = null
    var onDismiss: (() -> Unit)? = null
    var onDeleteChip: ((UUID) -> Unit)? = null
    var onCaretChanged: ((Int?) -> Unit)? = null

    /** The latest styling, published by [rememberAutocompleteTextStyling]; read by the transformations. */
    var styling: AutocompleteTextStyling? by mutableStateOf(null)
        internal set

    private var isUpdatingProgrammaticText = false
    private var lastSentCaretOffset: Int? = null

    /** Mirrors the reducer state and routes callbacks to [send]. */
    fun configure(
        state: ComposerAutocompleteState,
        isEnabled: Boolean,
        send: (ComposerAutocompleteAction) -> Unit,
    ) {
        this.isEnabled = isEnabled
        isOpen = state.isOpen
        hasSelectableRow = state.rows.any { it.isSelectable }
        activeTrigger = state.activeTrigger
        chips = state.chips
        caretUTF16Offset = state.caretUTF16Offset
        onMoveHighlight = { send(ComposerAutocompleteAction.MoveHighlight(it)) }
        onConfirmSelection = { send(ComposerAutocompleteAction.ConfirmSelection) }
        onDismiss = { send(ComposerAutocompleteAction.Dismissed) }
        onDeleteChip = { send(ComposerAutocompleteAction.ChipDeleted(it)) }
        onCaretChanged = { send(ComposerAutocompleteAction.CaretChanged(it)) }
    }

    /** Wrap a programmatic text replacement (draft set from the reducer) so it reports no caret. */
    fun beginProgrammaticTextUpdate() {
        isUpdatingProgrammaticText = true
    }

    fun endProgrammaticTextUpdate() {
        isUpdatingProgrammaticText = false
    }

    fun syncLastSentCaretOffset() {
        lastSentCaretOffset = caretUTF16Offset
    }

    /** Call after each user edit. */
    fun notifyCaretAfterEdit(text: String, selection: TextRange, composition: TextRange?) {
        emitCaretIfNeeded(text, selection, composition, requireDiffFromState = true)
    }

    /**
     * Where an edit left the caret, for the edit's own action ([ComposerAutocompleteAction.TextEdited]):
     * what [notifyCaretAfterEdit] would have sent on its own.
     */
    fun caretUpdateAfterEdit(text: String, selection: TextRange, composition: TextRange?): ComposerAutocompleteAction.CaretUpdate {
        if (!isEnabled || isUpdatingProgrammaticText || composition != null) return ComposerAutocompleteAction.CaretUpdate.Unchanged
        val actual = normalizedCaretOffset(selection, text.length)
        if (actual == caretUTF16Offset || actual == lastSentCaretOffset) return ComposerAutocompleteAction.CaretUpdate.Unchanged
        lastSentCaretOffset = actual
        return ComposerAutocompleteAction.CaretUpdate.Moved(actual)
    }

    /** Call when the selection moves. */
    fun selectionDidChange(text: String, selection: TextRange, composition: TextRange?, committedText: String) {
        if (text != committedText) return
        emitCaretIfNeeded(committedText, selection, composition, requireDiffFromState = false)
    }

    private fun emitCaretIfNeeded(text: String, selection: TextRange, composition: TextRange?, requireDiffFromState: Boolean) {
        if (!isEnabled || isUpdatingProgrammaticText || composition != null) return
        val actual = normalizedCaretOffset(selection, text.length)
        if (requireDiffFromState && actual == caretUTF16Offset) return
        if (actual == lastSentCaretOffset) return
        lastSentCaretOffset = actual
        onCaretChanged?.invoke(actual)
    }

    private fun normalizedCaretOffset(selection: TextRange, textLength: Int): Int? {
        if (selection.length > 0) return 0
        return if (selection.start < textLength) selection.start else null
    }

    /**
     * Intercepts Return, Tab and single-character Backspace over inline chips before the field
     * mutates text. [start] and [length] are the replaced UTF-16 range in [text]. Returns false
     * when it handled the edit.
     */
    fun shouldChangeText(text: String, start: Int, length: Int, replacement: String): Boolean {
        if (!isEnabled) return true
        if (isOpen && hasSelectableRow && (replacement == "\n" || replacement == "\r" || replacement == "\t")) {
            onConfirmSelection?.invoke()
            return false
        }
        // Single-character backspace at or inside an inline chip deletes the whole chip at once;
        // wider ranges delete normally and prune chips in `draftChanged`.
        if (replacement.isEmpty() && length == 1) {
            val resolved = AutocompleteTrigger.resolvedChipRanges(text, chips)
            for (entry in resolved) {
                val intersection = min(start + length, entry.end) - max(start, entry.start)
                if (intersection > 0 && !(start == entry.start && length == entry.length)) {
                    onDeleteChip?.invoke(entry.chip.id)
                    return false
                }
            }
        }
        return true
    }

    /**
     * For a value-based `BasicTextField`: whether to accept [new] in place of [old] (single
     * contiguous edits go through [shouldChangeText]).
     */
    fun shouldAcceptValueChange(old: String, new: String): Boolean {
        if (old == new) return true
        var prefix = 0
        val maxPrefix = min(old.length, new.length)
        while (prefix < maxPrefix && old[prefix] == new[prefix]) prefix++
        var suffix = 0
        while (suffix < min(old.length, new.length) - prefix &&
            old[old.length - 1 - suffix] == new[new.length - 1 - suffix]
        ) suffix++
        val replaced = old.length - prefix - suffix
        val replacement = new.substring(prefix, new.length - suffix)
        return shouldChangeText(old, prefix, replaced, replacement)
    }

    /** An [InputTransformation] for a `TextFieldState` field that applies [shouldChangeText]. */
    val inputTransformation: InputTransformation = object : InputTransformation {
        @OptIn(ExperimentalFoundationApi::class)
        override fun TextFieldBuffer.transformInput() {
            if (!isEnabled || changes.changeCount != 1) return
            val range = changes.getRange(0)
            val original = changes.getOriginalRange(0)
            val replacement = asCharSequence().subSequence(range.start, range.end).toString()
            if (!shouldChangeText(originalText.toString(), original.start, original.length, replacement)) {
                revertAllChanges()
            }
        }
    }

    /**
     * Hardware keys while the list is open: ↑/↓ move the highlight, Escape dismisses, Tab and
     * Return choose when a row is selectable. Use from `Modifier.onPreviewKeyEvent`. Returns true
     * when consumed.
     */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isEnabled || !isOpen) return false
        if (event.isShiftPressed || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
        val isDown = event.type == KeyEventType.KeyDown
        when (event.key) {
            Key.DirectionUp -> { if (isDown) onMoveHighlight?.invoke(-1); return true }
            Key.DirectionDown -> { if (isDown) onMoveHighlight?.invoke(1); return true }
            Key.Escape -> { if (isDown) onDismiss?.invoke(); return true }
            Key.Tab, Key.Enter, Key.NumPadEnter -> {
                if (!hasSelectableRow) return false
                if (isDown) onConfirmSelection?.invoke()
                return true
            }
            else -> return false
        }
    }

    /** Builds the styling for [text]. */
    fun buildStyling(text: String, colors: OpenCodeColors): AutocompleteTextStyling {
        val triggerColor = if (colors.isDark) Color(156, 192, 255) else Color(0, 122, 255)
        val trigger = activeTrigger?.takeIf { isOpen && it.utf16Start >= 0 && it.utf16End <= text.length && it.utf16End > it.utf16Start }
            ?.let { TextRange(it.utf16Start, it.utf16End) }
        val mentions = mutableListOf<AnnotatedString.Range<SpanStyle>>()
        for (entry in AutocompleteTrigger.resolvedChipRanges(text, chips)) {
            val style = mentionStyle(entry.chip.item.kind, colors) ?: continue
            mentions += AnnotatedString.Range(style, entry.start, entry.end)
        }
        return AutocompleteTextStyling(text, trigger, triggerColor, mentions)
    }

    private fun mentionStyle(kind: AutocompleteItem.Kind, colors: OpenCodeColors): SpanStyle? = when (kind) {
        AutocompleteItem.Kind.Agent -> SpanStyle(color = colors.syntaxType)
        AutocompleteItem.Kind.File -> SpanStyle(color = colors.syntaxNumber)
        AutocompleteItem.Kind.Session -> SpanStyle(color = colors.secondaryText, fontWeight = FontWeight.Medium)
        else -> null
    }

    private inline fun applyStyling(styling: AutocompleteTextStyling, length: Int, addStyle: (SpanStyle, Int, Int) -> Unit) {
        styling.trigger?.let { if (it.end <= length) addStyle(SpanStyle(color = styling.triggerColor), it.start, it.end) }
        for (mention in styling.mentions) addStyle(mention.item, mention.start, mention.end)
    }

    /** For a `TextFieldState` field: tints the trigger and colours mentions. */
    val outputTransformation: OutputTransformation = object : OutputTransformation {
        override fun TextFieldBuffer.transformOutput() {
            val current = styling ?: return
            if (!isEnabled || current.text != asCharSequence().toString()) return
            applyStyling(current, length) { style, s, e -> addStyle(style, s, e) }
        }
    }

    /** For a value-based field: the same styling as a [VisualTransformation] (identity offsets). */
    val visualTransformation: VisualTransformation = VisualTransformation { input ->
        val current = styling
        if (!isEnabled || current == null || current.text != input.text) {
            TransformedText(input, OffsetMapping.Identity)
        } else {
            val builder = AnnotatedString.Builder(input)
            applyStyling(current, input.text.length) { style, s, e -> builder.addStyle(style, s, e) }
            TransformedText(builder.toAnnotatedString(), OffsetMapping.Identity)
        }
    }
}

/**
 * Builds and publishes the draft's styling to [bridge] for its
 * [ComposerAutocompleteTextBridge.outputTransformation] / `visualTransformation`. Call it in the
 * text input with its text.
 */
@Composable
fun rememberAutocompleteTextStyling(bridge: ComposerAutocompleteTextBridge, text: String): AutocompleteTextStyling? {
    val colors = OpenCodeTheme.colors
    val enabled = bridge.isEnabled
    val chips = bridge.chips
    val trigger = bridge.activeTrigger
    val open = bridge.isOpen
    val styling = remember(enabled, text, chips, trigger, open, colors) {
        if (!enabled) null else bridge.buildStyling(text, colors)
    }
    SideEffect {
        if (bridge.styling != styling) bridge.styling = styling
    }
    return styling
}

/** The session view's `syncComposerAutocomplete(state:)`: mirrors [state] into [bridge] and routes its callbacks to [send]. */
@Composable
fun SyncComposerAutocomplete(
    state: ComposerAutocompleteState,
    isEnabled: Boolean,
    bridge: ComposerAutocompleteTextBridge,
    send: (ComposerAutocompleteAction) -> Unit,
) {
    val currentSend by rememberUpdatedState(send)
    SideEffect { bridge.configure(state, isEnabled) { currentSend(it) } }
}
