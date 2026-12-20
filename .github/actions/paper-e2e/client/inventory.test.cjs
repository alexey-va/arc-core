const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')
const registry = require('prismarine-registry')('26.3')
const Item = require('prismarine-item')(registry)
const bot = Object.assign(new EventEmitter(), {
  _client: new EventEmitter(), version: '26.3', registry, supportFeature: name => registry.supportFeature(name)
})
require('mineflayer/lib/plugins/inventory')(bot, {})

function update (slotId, name = 'paper', count = 64) {
  const item = name ? new Item(registry.itemsByName[name].id, count) : null
  bot._client.emit('set_player_inventory', { slotId, contents: Item.toNotch(item) })
}

function total () {
  return bot.inventory.items().filter(i => i.name === 'paper').reduce((n, i) => n + i.count, 0)
}

// A key in the offhand is debited while all 36 storage slots remain full.
for (let i = 0; i < 36; i++) update(i)
assert.equal(total(), 2304)
update(36, 'iron_boots', 1)
update(39, 'iron_helmet', 1)
update(40, 'tripwire_hook', 1)
assert.equal(bot.inventory.slots[5].name, 'iron_helmet')
assert.equal(bot.inventory.slots[8].name, 'iron_boots')
assert.equal(bot.inventory.slots[45].name, 'tripwire_hook')
update(40, null)
assert.equal(bot.inventory.slots[45], null)
update(41, null)
update(42, null)
assert.equal(total(), 2304)

// Updating a real hotbar slot still changes the same window index.
update(5, null)
assert.equal(bot.inventory.slots[41], null)
assert.equal(total(), 2240)
