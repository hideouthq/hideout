// Runs in the stock Play page. Deadlock refuses Custom Match, and with it the band there, while the player is in a party,
// so Hideout games get their own option beside it, built like Valve's.

import { mark, openGames } from '../ui.ts'

const lobby = $.GetContextPanel().FindChildTraverse('Option_Lobby')
if (lobby) {
  const row = lobby.GetParent()!
  const option = $.CreatePanel('Button', row, 'HideoutGamesOption')
  option.BLoadLayout('file://{resources}/layout/hideout/play.xml', false, false)
  row.MoveChildAfter(option, lobby)
  mark(option.FindChildTraverse('HPlayMark')!, 110)
  option.SetPanelEvent('onactivate', openGames)
}
