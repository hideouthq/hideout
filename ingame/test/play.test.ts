import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

class FakePanel {
  children: FakePanel[] = []
  parent: FakePanel | null = null
  activate: (() => void) | null = null
  readonly id: string
  constructor(id: string) {
    this.id = id
  }
  add(child: FakePanel): FakePanel {
    child.parent = this
    this.children.push(child)
    return child
  }
  GetParent() {
    return this.parent
  }
  FindChildTraverse(id: string): FakePanel | null {
    for (const c of this.children) {
      const found = c.id === id ? c : c.FindChildTraverse(id)
      if (found) return found
    }
    return null
  }
  MoveChildAfter(child: FakePanel, after: FakePanel) {
    this.children.splice(this.children.indexOf(child), 1)
    this.children.splice(this.children.indexOf(after) + 1, 0, child)
  }
  BLoadLayout(path: string) {
    const xml = readFileSync(new URL(`../src/${path.replace('file://{resources}/', '')}`, import.meta.url), 'utf8')
    for (const [, id] of xml.matchAll(/ id="([^"]+)"/g)) this.add(new FakePanel(id!))
    return true
  }
  SetPanelEvent(event: string, handler: () => void) {
    if (event === 'onactivate') this.activate = handler
  }
}

const dispatched: unknown[][] = []

async function openPlayPage(page: FakePanel, run: string): Promise<void> {
  Object.assign(globalThis, {
    $: {
      GetContextPanel: () => page,
      CreatePanel: (_type: string, parent: FakePanel, id: string) => parent.add(new FakePanel(id)),
      DispatchEvent: (...args: unknown[]) => dispatched.push(args),
    },
  })
  await import(`../src/entries/play.ts?${run}`)
}

test('the Play page lists Hideout games right after Custom Match, and it opens the games popup', async () => {
  const page = new FakePanel('CitadelPlayPage')
  const row = page.add(new FakePanel('SubModes')).add(new FakePanel('SubModesContainerTop'))
  for (const id of ['Option_PlayersVsBots', 'Option_Lobby', 'Option_Later']) row.add(new FakePanel(id))
  await openPlayPage(page, 'lobby')

  assert.deepEqual(row.children.map((c) => c.id), ['Option_PlayersVsBots', 'Option_Lobby', 'HideoutGamesOption', 'Option_Later'])
  dispatched.length = 0
  row.children[2]!.activate!()
  assert.deepEqual(dispatched, [['UIShowCustomLayoutPopupParameters', 'HideoutGames', 'file://{resources}/layout/hideout/games.xml', 'tab=games']])
})

test('a Play page without Custom Match is left as Valve built it', async () => {
  const page = new FakePanel('CitadelPlayPage')
  const row = page.add(new FakePanel('SubModesContainerTop'))
  row.add(new FakePanel('Option_PlayersVsBots'))
  await openPlayPage(page, 'no-lobby')

  assert.deepEqual(row.children.map((c) => c.id), ['Option_PlayersVsBots'])
})
