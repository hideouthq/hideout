package gg.hideouthq.feature.crash

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import gg.hideouthq.core.crash.Aftermath
import gg.hideouthq.core.crash.Blame
import gg.hideouthq.core.crash.CrashAction
import gg.hideouthq.core.crash.CrashDialog
import gg.hideouthq.core.crash.CrashReport
import gg.hideouthq.core.crash.CrashWatch
import gg.hideouthq.core.crash.Culprit
import gg.hideouthq.core.crash.Fix
import gg.hideouthq.core.crash.RoundStep
import gg.hideouthq.core.crash.Why
import gg.hideouthq.core.crash.fixFor
import gg.hideouthq.core.data.CatalogRepository
import gg.hideouthq.core.data.cachedModOf
import gg.hideouthq.core.designsystem.component.ButtonSize
import gg.hideouthq.core.designsystem.component.ButtonVariant
import gg.hideouthq.core.designsystem.component.CoverArt
import gg.hideouthq.core.designsystem.component.HideoutButton
import gg.hideouthq.core.designsystem.component.HideoutIconButton
import gg.hideouthq.core.designsystem.icon.HideoutIcons
import gg.hideouthq.core.designsystem.theme.HideoutShapes
import gg.hideouthq.core.designsystem.theme.HideoutTheme
import gg.hideouthq.core.library.LibraryState
import gg.hideouthq.core.library.LibraryStatus
import gg.hideouthq.core.library.ModLibrary
import gg.hideouthq.core.ui.AlertModal
import gg.hideouthq.core.ui.LibraryLabels
import gg.hideouthq.core.ui.WindowModal
import gg.hideouthq.core.ui.copyText
import gg.hideouthq.core.ui.helperOnTopEdge
import gg.hideouthq.core.ui.helperPeek
import gg.hideouthq.resources.Res
import gg.hideouthq.resources.crash_button_crashed
import gg.hideouthq.resources.crash_button_find
import gg.hideouthq.resources.crash_button_fine
import gg.hideouthq.resources.crash_button_fix_all
import gg.hideouthq.resources.crash_button_move_out
import gg.hideouthq.resources.crash_button_not_now
import gg.hideouthq.resources.crash_button_ok
import gg.hideouthq.resources.crash_button_reinstall
import gg.hideouthq.resources.crash_button_start
import gg.hideouthq.resources.crash_button_stop
import gg.hideouthq.resources.crash_button_turn_off
import gg.hideouthq.resources.crash_button_turn_off_together
import gg.hideouthq.resources.crash_close
import gg.hideouthq.resources.crash_damaged
import gg.hideouthq.resources.crash_damaged_also
import gg.hideouthq.resources.crash_details
import gg.hideouthq.resources.crash_details_copied
import gg.hideouthq.resources.crash_details_copy
import gg.hideouthq.resources.crash_details_hide
import gg.hideouthq.resources.crash_fix_done
import gg.hideouthq.resources.crash_fix_move_out
import gg.hideouthq.resources.crash_fix_refused
import gg.hideouthq.resources.crash_fix_reinstall
import gg.hideouthq.resources.crash_fix_turn_off
import gg.hideouthq.resources.crash_fix_turn_off_suspect
import gg.hideouthq.resources.crash_found
import gg.hideouthq.resources.crash_found_title
import gg.hideouthq.resources.crash_found_together
import gg.hideouthq.resources.crash_found_together_title
import gg.hideouthq.resources.crash_looking
import gg.hideouthq.resources.crash_named
import gg.hideouthq.resources.crash_named_foreign
import gg.hideouthq.resources.crash_none
import gg.hideouthq.resources.crash_none_changed
import gg.hideouthq.resources.crash_none_custom_game
import gg.hideouthq.resources.crash_none_game_file
import gg.hideouthq.resources.crash_none_no_mods
import gg.hideouthq.resources.crash_not_a_mod
import gg.hideouthq.resources.crash_not_a_mod_foreign
import gg.hideouthq.resources.crash_not_a_mod_foreign_title
import gg.hideouthq.resources.crash_not_a_mod_title
import gg.hideouthq.resources.crash_profile_not_back
import gg.hideouthq.resources.crash_profile_not_back_title
import gg.hideouthq.resources.crash_round_ask
import gg.hideouthq.resources.crash_round_ask_title
import gg.hideouthq.resources.crash_round_body
import gg.hideouthq.resources.crash_round_not_set_up
import gg.hideouthq.resources.crash_round_preparing
import gg.hideouthq.resources.crash_round_profile
import gg.hideouthq.resources.crash_round_quit
import gg.hideouthq.resources.crash_round_repro
import gg.hideouthq.resources.crash_round_title
import gg.hideouthq.resources.crash_search_offer
import gg.hideouthq.resources.crash_steam_checked
import gg.hideouthq.resources.crash_steam_validate
import gg.hideouthq.resources.crash_steam_will_check
import gg.hideouthq.resources.crash_suspect
import gg.hideouthq.resources.crash_suspect_interface
import gg.hideouthq.resources.crash_tag_crashes
import gg.hideouthq.resources.crash_tag_damaged
import gg.hideouthq.resources.crash_tag_loading
import gg.hideouthq.resources.crash_tag_not_yours
import gg.hideouthq.resources.crash_title
import gg.hideouthq.resources.crash_title_damaged
import gg.hideouthq.resources.crash_title_damaged_file
import gg.hideouthq.resources.crash_title_suspect
import gg.hideouthq.resources.notice_try_again
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The one dialog about a crash, over everything, once no other dialog is open. It says what happened in plain words,
 * offers one fix, and keeps what a bug report needs under Details. Nothing shows without a [crashes] watch.
 */
@Composable
fun CrashDialog(crashes: CrashWatch?, modLibrary: ModLibrary, catalog: CatalogRepository, modal: WindowModal, onStart: () -> Unit) {
    if (crashes == null) return
    val dialog by crashes.dialog.collectAsState()
    val library by modLibrary.state.collectAsState()
    var holding by remember { mutableStateOf(false) }
    var last by remember { mutableStateOf<CrashDialog?>(null) }
    if (dialog != null) last = dialog
    val visible = dialog != null && (dialog as? CrashDialog.Round)?.step != RoundStep.GameRunning && (holding || !modal.isOpen)
    LaunchedEffect(visible, dialog) { holding = visible }
    val shown = last ?: return
    val focus = remember { FocusRequester() }
    // Read so a dialog shown before the catalogue loaded gets its cover once it does.
    catalog.mods.collectAsState(emptyList()).value
    val content = contentOf(shown, library) { installId -> library.record(installId)?.let(catalog::cachedModOf)?.cover?.url }
    val dismiss = if (shown is CrashDialog.Round) CrashAction.StopSearching else CrashAction.Dismiss
    AlertModal(visible, modal, content.title, { crashes.act(dismiss) }, focus, width = DialogWidth, padding = 0.dp) {
        Column(Modifier.fillMaxWidth().helperOnTopEdge(helperPeek(DialogHeight)).testTag("crash-dialog")) {
            Row(Modifier.padding(start = 24.dp, top = 22.dp, end = 14.dp), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(content.title, style = HideoutTheme.typography.titleDialog, color = MaterialTheme.colorScheme.onSurface)
                    content.paragraphs.forEach { Text(it, style = HideoutTheme.typography.bodyDialog, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                HideoutIconButton(HideoutIcons.Close, stringResource(Res.string.crash_close), { crashes.act(dismiss) }, Modifier.offset(y = (-6).dp), iconSize = 16.dp)
            }
            content.culprit?.let { CulpritRow(it, Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp)) }
            content.details?.let { DetailsSection(it) }
            Row(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 20.dp, top = 18.dp, bottom = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                content.buttons.forEachIndexed { index, button ->
                    HideoutButton(
                        button.label, { button.action?.let(crashes::act) ?: onStart() },
                        if (index == content.buttons.lastIndex) Modifier.focusRequester(focus) else Modifier,
                        variant = button.variant, leadingIcon = button.icon, leadingIconSize = 16.dp, enabled = button.enabled,
                    )
                }
            }
        }
    }
}

private class Content(val title: String, val paragraphs: List<String>, val culprit: CulpritView?, val buttons: List<DialogButton>, val details: String?)

/** [seed] and [coverUrl] are the library row's, so the dialog shows the cover the player knows the mod by. */
private class CulpritView(val name: String, val tag: Tag, val seed: String, val coverUrl: String?)

private enum class Tag { Damaged, Loading, NotYours, Found }

/** A button whose [action] goes to the watch; none starts the game. */
private class DialogButton(val label: String, val action: CrashAction?, val variant: ButtonVariant, val icon: ImageVector? = null, val enabled: Boolean = true)

@Composable
private fun contentOf(dialog: CrashDialog, library: LibraryState, cover: (String) -> String?): Content = when (dialog) {
    is CrashDialog.Looking -> Content(stringResource(Res.string.crash_title), listOf(stringResource(Res.string.crash_looking)), null, emptyList(), null)
    is CrashDialog.Ready -> reportContent(dialog, library, cover)
    is CrashDialog.Round -> roundContent(dialog)
    is CrashDialog.Found -> foundContent(dialog, library, cover)
    is CrashDialog.NotAMod -> Content(
        stringResource(if (dialog.foreign.isEmpty()) Res.string.crash_not_a_mod_title else Res.string.crash_not_a_mod_foreign_title),
        listOf(
            if (dialog.foreign.isEmpty()) stringResource(Res.string.crash_not_a_mod)
            else pluralStringResource(Res.plurals.crash_not_a_mod_foreign, dialog.foreign.size, listed(dialog.foreign)),
        ),
        null,
        listOf(DialogButton(stringResource(Res.string.crash_button_ok), CrashAction.Dismiss, ButtonVariant.Primary)), null,
    )
    is CrashDialog.ProfileNotBack -> Content(
        stringResource(Res.string.crash_profile_not_back_title), listOf(stringResource(Res.string.crash_profile_not_back, LibraryLabels.problem(dialog.problem))), null,
        listOf(
            DialogButton(stringResource(Res.string.crash_button_not_now), CrashAction.Dismiss, ButtonVariant.Text),
            DialogButton(stringResource(Res.string.notice_try_again), CrashAction.TryAgain, ButtonVariant.Primary),
        ),
        null,
    )
}

@Composable
private fun roundContent(round: CrashDialog.Round): Content {
    val stop = DialogButton(stringResource(Res.string.crash_button_stop), CrashAction.StopSearching, ButtonVariant.Text)
    if (round.step == RoundStep.AskDidItCrash) return Content(
        stringResource(Res.string.crash_round_ask_title), listOf(stringResource(Res.string.crash_round_ask, round.playedSeconds)), null,
        listOf(
            stop,
            DialogButton(stringResource(Res.string.crash_button_fine), CrashAction.DidItCrash(false), ButtonVariant.Tonal),
            DialogButton(stringResource(Res.string.crash_button_crashed), CrashAction.DidItCrash(true), ButtonVariant.Primary),
        ),
        null,
    )
    val ready = round.step == RoundStep.ReadyToStart
    val repro = stringResource(Res.string.crash_round_repro, round.repro.secondsIn)
    val body = when {
        ready -> "${stringResource(Res.string.crash_round_body, round.modsOn, round.modsTotal)} $repro"
        round.problem != null -> stringResource(Res.string.crash_round_not_set_up, LibraryLabels.problem(round.problem))
        else -> stringResource(Res.string.crash_round_preparing)
    }
    val next = if (round.problem != null) DialogButton(stringResource(Res.string.notice_try_again), CrashAction.TryAgain, ButtonVariant.Primary)
    else DialogButton(stringResource(Res.string.crash_button_start), null, ButtonVariant.Primary, HideoutIcons.Play, enabled = ready)
    return Content(
        stringResource(Res.string.crash_round_title, round.number, round.estimate),
        listOf(body, "${stringResource(Res.string.crash_round_quit, round.repro.secondsIn + 30)} ${stringResource(Res.string.crash_round_profile)}"),
        null,
        listOf(stop, next),
        null,
    )
}

@Composable
private fun foundContent(found: CrashDialog.Found, library: LibraryState, cover: (String) -> String?): Content {
    val fixes = found.mods.mapNotNull { fixFor(it, library) }
    val one = found.mods.singleOrNull()
    val names = listed(found.mods.map { "“${it.title}”" })
    val buttons = if (fixes.isEmpty()) listOf(DialogButton(stringResource(Res.string.crash_button_ok), CrashAction.Dismiss, ButtonVariant.Primary)) else listOf(
        DialogButton(stringResource(Res.string.crash_button_not_now), CrashAction.Dismiss, ButtonVariant.Text),
        DialogButton(
            when {
                one == null -> stringResource(Res.string.crash_button_turn_off_together)
                fixes.single() is Fix.Reinstall -> stringResource(Res.string.crash_button_reinstall, one.title)
                else -> stringResource(Res.string.crash_button_turn_off, one.title)
            },
            CrashAction.Fix, ButtonVariant.Primary,
        ),
    )
    return if (one != null) Content(stringResource(Res.string.crash_found_title, one.title), listOf(stringResource(Res.string.crash_found, one.title)), CulpritView(one.title, Tag.Found, one.installId, cover(one.installId)), buttons, null)
    else Content(stringResource(Res.string.crash_found_together_title), listOf(stringResource(Res.string.crash_found_together, names)), null, buttons, null)
}

@Composable
private fun reportContent(ready: CrashDialog.Ready, library: LibraryState, cover: (String) -> String?): Content {
    val report = ready.report
    val fixes = report.fixes(library)
    val blame = report.blame
    val culprit = report.culprits().firstOrNull()
    val title = when (blame) {
        is Blame.Named -> stringResource(if (culprit is Culprit.Foreign) Res.string.crash_title_damaged_file else Res.string.crash_title_damaged)
        is Blame.Damaged -> stringResource(Res.string.crash_title_damaged)
        is Blame.Suspect -> stringResource(Res.string.crash_title_suspect, culprit.label())
        is Blame.Unattributed -> stringResource(Res.string.crash_title)
    }
    val what = when (blame) {
        is Blame.Named -> if (culprit is Culprit.Foreign) stringResource(Res.string.crash_named_foreign, culprit.name) else stringResource(Res.string.crash_named, culprit.label())
        is Blame.Damaged -> stringResource(Res.string.crash_damaged, culprit.label()) +
            (if (blame.alsoDamaged.isEmpty()) "" else " " + stringResource(Res.string.crash_damaged_also, blame.alsoDamaged.joinToString { "“${it.title}”" }))
        is Blame.Suspect -> stringResource(Res.string.crash_suspect, resourceLabel(blame.resource.value))
        is Blame.Unattributed -> when (blame.why) {
            Why.GamesOwnFile, Why.NoModHoldsIt -> stringResource(Res.string.crash_none_game_file)
            Why.NoModsOn -> stringResource(Res.string.crash_none_no_mods)
            Why.CustomGame -> stringResource(Res.string.crash_none_custom_game)
            Why.ChangedSince -> stringResource(Res.string.crash_none_changed)
            else -> stringResource(Res.string.crash_none)
        }
    }
    val fixLine = when {
        blame is Blame.Unattributed -> when {
            (blame.why == Why.GamesOwnFile || blame.why == Why.NoModHoldsIt) && !report.steamChecks -> stringResource(Res.string.crash_steam_validate)
            blame.canSearch -> stringResource(Res.string.crash_search_offer)
            else -> null
        }
        fixes.isEmpty() -> stringResource(Res.string.crash_fix_done)
        fixes.all { it is Fix.Reinstall } -> stringResource(Res.string.crash_fix_reinstall)
        fixes.all { it is Fix.MoveOut } -> stringResource(Res.string.crash_fix_move_out)
        blame is Blame.Suspect -> stringResource(Res.string.crash_fix_turn_off_suspect)
        else -> stringResource(Res.string.crash_fix_turn_off)
    }
    val aftermath = when (report.aftermath(library)) {
        Aftermath.WillCheck -> stringResource(Res.string.crash_steam_will_check)
        Aftermath.AlreadyOff -> stringResource(Res.string.crash_steam_checked)
        null -> null
    }
    val view = when (culprit) {
        is Culprit.Mod -> CulpritView(culprit.title, if (blame is Blame.Suspect) Tag.Loading else Tag.Damaged, culprit.installId, cover(culprit.installId))
        is Culprit.Foreign -> CulpritView(culprit.name, Tag.NotYours, culprit.name, null)
        null -> null
    }
    val buttons = when {
        fixes.isNotEmpty() -> listOf(
            DialogButton(stringResource(Res.string.crash_button_not_now), CrashAction.Dismiss, ButtonVariant.Text),
            DialogButton(fixLabel(fixes, report), CrashAction.Fix, ButtonVariant.Primary, HideoutIcons.Download.takeIf { fixes.singleOrNull() is Fix.Reinstall }),
        )
        blame is Blame.Unattributed && blame.canSearch -> listOf(
            DialogButton(stringResource(Res.string.crash_button_find), CrashAction.FindTheMod, ButtonVariant.Tonal, HideoutIcons.Search),
            DialogButton(stringResource(Res.string.crash_button_ok), CrashAction.Dismiss, ButtonVariant.Primary),
        )
        else -> listOf(DialogButton(stringResource(Res.string.crash_button_ok), CrashAction.Dismiss, ButtonVariant.Primary))
    }
    val refused = ready.problem?.takeIf { fixes.isNotEmpty() }?.let { stringResource(Res.string.crash_fix_refused, LibraryLabels.problem(it)) }
    return Content(title, listOfNotNull("$what${fixLine?.let { " $it" }.orEmpty()}", aftermath, refused), view, buttons, report.details)
}

@Composable
private fun fixLabel(fixes: List<Fix>, report: CrashReport): String {
    val titles = report.culprits().filterIsInstance<Culprit.Mod>().associate { it.installId to it.title }
    return when (val fix = fixes.singleOrNull()) {
        is Fix.Reinstall -> stringResource(Res.string.crash_button_reinstall, titles[fix.installId].orEmpty())
        is Fix.TurnOff -> stringResource(Res.string.crash_button_turn_off, titles[fix.installId].orEmpty())
        is Fix.MoveOut -> stringResource(Res.string.crash_button_move_out)
        null -> stringResource(Res.string.crash_button_fix_all, fixes.size)
    }
}

private fun listed(names: List<String>): String = if (names.size < 2) names.joinToString() else "${names.dropLast(1).joinToString()} and ${names.last()}"

@Composable
private fun resourceLabel(path: String): String =
    if (path.startsWith("panorama/")) stringResource(Res.string.crash_suspect_interface) else path.substringAfterLast('/').removeSuffix("_c")

private fun Culprit?.label(): String = when (this) {
    is Culprit.Mod -> title
    is Culprit.Foreign -> name
    null -> ""
}

@Composable
private fun CulpritRow(culprit: CulpritView, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val colors = HideoutTheme.colors
    Row(
        modifier.fillMaxWidth().background(scheme.surfaceContainerHigh, RoundedCornerShape(16.dp)).padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverArt(culprit.seed, Modifier.size(44.dp), shape = HideoutShapes.Thumb, imageUrl = culprit.coverUrl)
        Text(culprit.name, Modifier.weight(1f), style = HideoutTheme.typography.titleRow, color = scheme.onSurface, maxLines = 1)
        val (fill, ink, label) = when (culprit.tag) {
            Tag.Damaged -> Triple(colors.cautionContainer, colors.caution, stringResource(Res.string.crash_tag_damaged))
            Tag.Loading -> Triple(scheme.surfaceContainerHighest, scheme.onSurfaceVariant, stringResource(Res.string.crash_tag_loading))
            Tag.NotYours -> Triple(scheme.surfaceContainerHighest, scheme.onSurfaceVariant, stringResource(Res.string.crash_tag_not_yours))
            Tag.Found -> Triple(colors.cautionContainer, colors.caution, stringResource(Res.string.crash_tag_crashes))
        }
        Box(Modifier.height(24.dp).background(fill, HideoutShapes.Full).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
            Text(label, style = HideoutTheme.typography.labelVersionTag, color = ink, maxLines = 1)
        }
    }
}

@Composable
private fun DetailsSection(details: String) {
    var open by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp)) {
        HideoutButton(
            stringResource(if (open) Res.string.crash_details_hide else Res.string.crash_details), { open = !open }, Modifier.offset(x = (-12).dp),
            variant = ButtonVariant.Text, size = ButtonSize.Small,
            trailingIcon = if (open) HideoutIcons.ChevronUp else HideoutIcons.ChevronDown, trailingIconSize = 14.dp,
            contentPadding = PaddingValues(horizontal = 12.dp),
        )
        if (open) Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                details,
                Modifier.fillMaxWidth().background(scheme.surfaceContainerLowest, RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 12.dp),
                style = HideoutTheme.typography.monoCode, color = scheme.onSurfaceVariant,
            )
            HideoutButton(
                stringResource(if (copied) Res.string.crash_details_copied else Res.string.crash_details_copy),
                { scope.launch { copied = clipboard.copyText(details) } }, Modifier.offset(x = (-12).dp),
                variant = ButtonVariant.Text, size = ButtonSize.Small,
                leadingIcon = HideoutIcons.Copy, leadingIconSize = 14.dp, contentPadding = PaddingValues(horizontal = 12.dp),
            )
        }
    }
}

private val DialogWidth = 520.dp
private val DialogHeight = 320.dp

private fun LibraryState.record(installId: String) = (library as? LibraryStatus.Ready)?.records?.firstOrNull { it.installId == installId }
