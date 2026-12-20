import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { test, expect, waitUntil } from '@drownek/plugwright';

// Console commands are asynchronous. A unique acknowledgement confirms Paper processed them.
async function consoleCommands(server, player, commands) {
  const marker = `fixture-${randomUUID()}`;
  for (const command of commands) server.execute(command);
  server.execute(`minecraft:tellraw ${player.username} {"text":"${marker}"}`);
  await expect(player).toHaveReceivedMessage(marker);
}

function blockAt(player, x, z) {
  return player.bot.blockAt(player.bot.entity.position.clone().set(x, 64, z))?.name;
}

async function hasBlock(player, x, z, material, signal) {
  await waitUntil(() => blockAt(player, x, z) === material, {
    timeout: 10000, signal,
    message: `${player.username}: expected ${material} at ${x},64,${z}`,
  });
}

async function walkToX(player, x, signal) {
  const direction = Math.sign(x - player.bot.entity.position.x);
  await player.bot.look(-direction * Math.PI / 2, 0, true);
  player.bot.setControlState('forward', true);
  try {
    await waitUntil(() => direction * (player.bot.entity.position.x - x) >= 0, {
      timeout: 5000, interval: 25, signal, message: `Walking to x=${x} failed`,
    });
  } finally {
    player.bot.clearControlStates();
  }
}

async function prepare(server, player, z, signal) {
  await consoleCommands(server, player, [
    'minecraft:gamerule minecraft:random_tick_speed 0',
    'minecraft:time set noon',
    `minecraft:fill -4 64 ${z - 3} 12 64 ${z + 3} grass_block`,
    `minecraft:fill -4 65 ${z - 3} 12 69 ${z + 3} air`,
    `minecraft:fillbiome -4 64 ${z - 3} 12 69 ${z + 3} plains`,
  ]);
  await player.teleport(0.5, 65, z + 0.5);
  await hasBlock(player, 1, z, 'grass_block', signal);
  await waitUntil(() => player.bot.entity.onGround, { signal });
}

async function walkLaps(player, signal) {
  for (let lap = 0; lap < 4; lap++) {
    await walkToX(player, 2.5, signal);
    await walkToX(player, 0.5, signal);
  }
}

async function observeWalkingSpeed(player, predicate, action, signal) {
  const client = player.bot._client;
  return new Promise((resolve, reject) => {
    let timeout;
    let observedSpeed;
    let actionCompleted = false;
    const finish = () => {
      if (observedSpeed === undefined || !actionCompleted) return;
      cleanup();
      resolve(observedSpeed);
    };
    const cleanup = () => {
      client.removeListener('abilities', onAbilities);
      clearTimeout(timeout);
      signal?.removeEventListener('abort', onAbort);
    };
    const onAbort = () => {
      cleanup();
      reject(signal.reason ?? new Error('aborted'));
    };
    const onAbilities = (packet) => {
      if (typeof packet.walkingSpeed === 'number' && predicate(packet.walkingSpeed)) {
        observedSpeed = packet.walkingSpeed;
        finish();
      }
    };
    client.on('abilities', onAbilities);
    timeout = setTimeout(() => {
      cleanup();
      reject(new Error('Paper did not send the expected native walking-speed packet'));
    }, 10000);
    signal?.addEventListener('abort', onAbort, { once: true });
    Promise.resolve().then(action).then(() => {
      actionCompleted = true;
      finish();
    }).catch((error) => {
      cleanup();
      reject(error);
    });
  });
}

test('walking wears grass into a trail on real Paper', async ({ player, server, signal }) => {
  await prepare(server, player, 0, signal);
  await walkLaps(player, signal);
  await hasBlock(player, 1, 0, 'dirt', signal);
});

test('trails off prevents wear; trails on restores it', async ({ player, server, signal }) => {
  await prepare(server, player, 8, signal);
  player.chat('/trails off');
  await expect(player).toHaveReceivedMessage('Your trails are now disabled');
  await walkLaps(player, signal);
  assert.equal(blockAt(player, 1, 8), 'grass_block');
  player.chat('/trails on');
  await expect(player).toHaveReceivedMessage('Your trails are now enabled');
  await walkLaps(player, signal);
  await hasBlock(player, 1, 8, 'dirt', signal);
});

test('native trail speed boost applies on a worn block and restores after leaving it', async ({ player, server, signal }) => {
  await prepare(server, player, 24, signal);
  await walkLaps(player, signal);
  await hasBlock(player, 1, 24, 'dirt', signal);
  await player.teleport(0.5, 65, 24.5);
  await observeWalkingSpeed(player, (speed) => speed > 0.1001, () => walkToX(player, 1.7, signal), signal);
  const restored = await observeWalkingSpeed(player, (speed) => speed <= 0.10001, () => walkToX(player, 3.5, signal), signal);
  assert.ok(Math.abs(restored - 0.1) <= 0.00001, `Expected native speed to restore to 0.1, got ${restored}`);
});

test('native idle decay regresses a worn trail after the fixture idle window', async ({ player, server, signal }) => {
  await prepare(server, player, 32, signal);
  await walkLaps(player, signal);
  await hasBlock(player, 1, 32, 'dirt', signal);
  // Stay on the prepared floor, beyond the five-block decay exclusion radius.
  await player.teleport(10.5, 65, 32.5);
  const diagnose = async (phase) => {
    console.log(`TRAILS_DECAY_DIAGNOSTIC phase=${phase} wall_ms=${Date.now()} client_material=${blockAt(player, 1, 32)} player=${player.bot.entity.position}`);
    const commands = [
      'trails qa inspect world 1 64 32',
      `minecraft:execute if loaded 1 64 32 run tellraw ${player.username} {"text":"decay-diagnostic-target-loaded-${phase}"}`,
    ];
    // Stats enumerates chunk metadata, so only request it after the original oracle failed.
    if (phase === 'failure') commands.unshift('trails qa stats');
    await consoleCommands(server, player, commands);
  };
  await diagnose('before_wait');
  // This three-block fixture needs up to three eligible passes at 100% decay:
  // clear its base-stage edge neighbours, count the centre down to zero, then
  // regress its DIRT stage to GRASS_BLOCK (TrailProgressEngine.decay/edge-first).
  // Allow one already-running pass whose captured time predates the idle minute.
  // CI observed 121 loaded chunks across three worlds. Six queued scheduler turns
  // per chunk plus the 20-tick interval is a conservative scan allowance, not an IO SLA.
  const idleWindowMs = 60_000; // fixtures/config.yml minimum-idle-minutes: 1
  const scanAllowanceMs = 121 * 6 * 50 + 20 * 50;
  const decayWaitBudgetMs = idleWindowMs + 4 * scanAllowanceMs + 20_000; // 229,200ms incl. CI slack
  try {
    await waitUntil(() => blockAt(player, 1, 32) === 'grass_block', {
      signal,
      timeout: decayWaitBudgetMs,
      interval: 500,
      message: 'Native idle trail decay did not restore the worn block',
    });
  } catch (error) {
    await diagnose('failure').catch((diagnosticError) => console.error('Decay diagnostic failed', diagnosticError));
    throw error;
  }
});

test('road preview is private; commit and undo update both clients', async ({ player, server, createPlayer, signal }) => {
  await prepare(server, player, 16, signal);
  await player.makeOp();
  player.chat('/trails off');
  await expect(player).toHaveReceivedMessage('Your trails are now disabled');
  const observer = await createPlayer({ username: 'RoadObserver' });
  await observer.teleport(4.5, 65, 18.5);
  await hasBlock(observer, 2, 16, 'grass_block', signal);

  player.chat('/trails build start footpath');
  await expect(player).toHaveReceivedMessage('Road preview footpath is enabled');
  await walkToX(player, 6.5, signal);
  await hasBlock(player, 2, 16, 'yellow_concrete', signal);
  assert.equal(blockAt(observer, 2, 16), 'grass_block');
  // Read authoritative server state as well as the two clients' packet-backed views.
  const marker = `world-unchanged-${randomUUID()}`;
  server.execute(`minecraft:execute if block 2 64 16 grass_block run tellraw ${observer.username} {"text":"${marker}"}`);
  await expect(observer).toHaveReceivedMessage(marker);

  player.chat('/trails build commit');
  await expect(player).toHaveReceivedMessage(/Committed \d+ road blocks/);
  await hasBlock(player, 2, 16, 'dirt_path', signal);
  await hasBlock(observer, 2, 16, 'dirt_path', signal);
  // A later edit must veto the whole undo, including the untouched start of the road.
  await hasBlock(observer, 4, 16, 'dirt_path', signal);
  await consoleCommands(server, observer, ['minecraft:setblock 4 64 16 gold_block']);
  await hasBlock(player, 4, 16, 'gold_block', signal);
  player.chat('/trails build undo');
  await expect(player).toHaveReceivedMessage('Undo stopped because at least one road block changed');
  const preserved = randomUUID();
  server.execute(`minecraft:execute if block 2 64 16 dirt_path if block 4 64 16 gold_block run tellraw ${observer.username} {"text":"${preserved}"}`);
  await expect(observer).toHaveReceivedMessage(preserved);
  await consoleCommands(server, observer, ['minecraft:setblock 4 64 16 dirt_path']);
  await hasBlock(player, 4, 16, 'dirt_path', signal);
  player.chat('/trails build undo');
  await expect(player).toHaveReceivedMessage(/Restored \d+ blocks from the last road commit/);
  await hasBlock(player, 2, 16, 'grass_block', signal);
  await hasBlock(observer, 2, 16, 'grass_block', signal);
  await hasBlock(observer, 4, 16, 'grass_block', signal);
  player.chat('/trails build undo');
  await expect(player).toHaveReceivedMessage('There is no road commit to undo.');
});
