import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import test from 'node:test';
import { finishClientTicks } from './client.cjs';

function client() {
  const events = [];
  const bot = new EventEmitter();
  bot._client = { state: 'play', write: name => events.push(name) };
  finishClientTicks(bot);
  return { bot, events };
}

test('spawn, movement and consecutive teleports each finish one client tick', async () => {
  const { bot, events } = client();
  bot.emit('physicsTick');
  for (const packet of ['position', 'position_look', 'position_look']) {
    bot._client.write(packet, {});
    bot.emit('move');
  }
  await Promise.resolve();
  assert.deepEqual(events, [
    'tick_end', 'position', 'tick_end', 'position_look', 'tick_end', 'position_look', 'tick_end',
  ]);
});

test('stationary catch-up ticks finish separately without leaking into configuration or a closed client', async () => {
  const { bot, events } = client();
  bot.emit('physicsTick');
  bot.emit('physicsTick');
  await Promise.resolve();
  assert.deepEqual(events, ['tick_end', 'tick_end', 'tick_end']);
  bot._client.state = 'configuration';
  bot.emit('physicsTick');
  bot.emit('move');
  await Promise.resolve();
  bot._client.state = 'play';
  bot.emit('physicsTick');
  bot.emit('end');
  await Promise.resolve();
  assert.equal(bot.listenerCount('move'), 0);
  assert.equal(bot.listenerCount('physicsTick'), 0);
  assert.equal(events.length, 3);
});
