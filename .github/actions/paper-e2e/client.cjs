'use strict';

// Mineflayer 4.39 does not send tick_end. Paper 26.3 accepts one position per
// client tick, including the first teleport. Attach to every new bot on rejoin.
function finishClientTicks(bot) {
  const client = bot._client;
  let pending = false;
  function finish() {
    pending = false;
    if (client.state === 'play' && !client.ended) client.write('tick_end', {});
  }
  function tick() {
    if (pending) finish(); // Catch-up ticks can share one timer callback.
    pending = true;
    queueMicrotask(() => { if (pending) finish(); });
  }
  bot.on('physicsTick', tick);
  bot.on('move', finish);
  bot.once('end', () => {
    pending = false;
    bot.off('physicsTick', tick);
    bot.off('move', finish);
  });
  finish();
}

// The Gradle plugin launches npm and other Node programs too. Only the pinned
// Plugwright CLI gets this adapter, and it always uses its own Mineflayer.
if (process.argv[1]?.endsWith('/@drownek/plugwright/dist/cli.js')) {
  const mineflayer = require('node:module').createRequire(process.argv[1])('mineflayer');
  const create = mineflayer.createBot;
  mineflayer.createBot = options => {
    const bot = create(options);
    bot.once('spawn', () => finishClientTicks(bot));
    return bot;
  };
}
module.exports = { finishClientTicks };
