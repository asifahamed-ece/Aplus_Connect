#!/usr/bin/env node
/**
 * One MPRIS player per phone app, without a session bus.
 *
 * node scripts/check-mpris-players.js
 */
'use strict';

const assert = require('assert');
const { EventEmitter } = require('events');

const protocol = require('../services/companion-protocol');
const CompanionService = require('../services/companion');
const { MprisPlayers, MprisService, busNameFor, identityFor } = require('../services/mpris');

const track = (pkg, title, extra = {}) =>
  protocol.parseMediaState(
    protocol.buildMediaState({ pkg, app: pkg, title, playing: true, perApp: true, ...extra })
  );

/** The manager, over players that only record what happens to them. */
function setup() {
  const made = [];
  const manager = new MprisPlayers({
    createPlayer: (options) => {
      const player = Object.assign(new EventEmitter(), options, { calls: [], titles: [] });
      player.update = (state) => { player.calls.push('update'); player.titles.push(state.title); };
      player.start = () => player.calls.push('start');
      player.stop = () => player.calls.push('stop');
      made.push(player);
      return player;
    },
  });
  const commands = [];
  manager.on('command', (...args) => commands.push(args));
  return { manager, made, commands };
}

const checks = {
  'every app gets a player of its own'() {
    const { manager, made } = setup();
    manager.update(track('com.spotify.music', 'Song', { app: 'Spotify', playing: false }), 'Reno');
    manager.update(track('com.google.youtube', 'Video', { app: 'YouTube' }), 'Reno');
    manager.update(track('com.spotify.music', 'Next song', { app: 'Spotify' }), 'Reno');
    assert.deepStrictEqual(made.map((p) => p.identity), ['Spotify - Reno', 'YouTube - Reno']);
    assert.deepStrictEqual(made.map((p) => p.titles), [['Song', 'Next song'], ['Video']]);
    assert.deepStrictEqual(made[0].calls, ['update', 'start', 'update'], 'published while empty');
  },

  'a command names the app it is for'() {
    const { manager, made, commands } = setup();
    manager.update(track('a.one', 'A'));
    manager.update(track('b.two', 'B'));
    made[0].emit('command', 'pause', undefined);
    made[1].emit('command', 'seek', 42);
    assert.deepStrictEqual(commands, [['pause', undefined, 'a.one'], ['seek', 42, 'b.two']]);
  },

  'one app ending leaves the others alone'() {
    const { manager, made } = setup();
    manager.update(track('a.one', 'A'));
    manager.update(track('b.two', 'B'));
    manager.remove('a.one');
    manager.remove('never.seen');
    assert.deepStrictEqual([...manager.players.keys()], ['b.two']);
    assert.ok(made[0].calls.includes('stop') && !made[1].calls.includes('stop'));
    manager.update(track('a.one', 'A again'));
    assert.strictEqual(made.length, 3, 'an app that came back got no new player');
  },

  'a phone that goes away takes all its players'() {
    const { manager, made } = setup();
    manager.update(track('a.one', 'A'));
    manager.update(track('b.two', 'B'));
    manager.clear();
    assert.strictEqual(manager.players.size, 0);
    assert.ok(made.every((p) => p.calls.at(-1) === 'stop'));
  },

  'an older phone keeps its single player'() {
    const { manager, made, commands } = setup();
    manager.update(track('a.one', 'A', { perApp: false }));
    manager.update(track('b.two', 'B', { perApp: false }));
    assert.strictEqual(made.length, 1, 'one session at a time, so one player');
    assert.strictEqual(made[0].busName, undefined, 'it keeps the name it always had');
    made[0].emit('command', 'next', undefined);
    assert.deepStrictEqual(commands, [['next', undefined, undefined]]);
    manager.update(track('b.two', '', { perApp: false, idle: true }));
    assert.strictEqual(manager.players.size, 0, 'an idle phone kept its player');
  },

  'the single player does not linger next to the real ones'() {
    const { manager } = setup();
    manager.update(track('a.one', 'A', { perApp: false }));
    manager.update(track('a.one', 'A'));
    assert.deepStrictEqual([...manager.players.keys()], ['a.one']);
    manager.update(track('a.one', 'A', { perApp: false }));
    assert.deepStrictEqual([...manager.players.keys()], ['']);
  },

  'bus names are legal whatever the package is called'() {
    const name = 'org.mpris.MediaPlayer2.aplusconnect';
    assert.strictEqual(busNameFor('com.spotify.music'), `${name}.com_spotify_music`);
    assert.strictEqual(busNameFor('1x-y'), `${name}._1x_y`);
    assert.ok(busNameFor('a'.repeat(400)).length <= 255);
    assert.strictEqual(identityFor('Spotify', ''), 'Spotify');
    assert.strictEqual(identityFor('', ''), 'A+ Connect');
  },

  'a withdrawn player never starts'() {
    const player = new MprisService();
    player.stop();
    player.start();
    assert.strictEqual(player.bus, null, 'it connected after it was withdrawn');
  },

  async 'a connection is only closed once the bus has answered'() {
    // Ending a socket that is still connecting is a segmentation fault.
    const player = new MprisService();
    let answer;
    let closed = 0;
    player.connect = () => ({
      on() {}, export() {}, disconnect: () => { closed += 1; },
      requestName: () => new Promise((resolve) => { answer = resolve; }),
    });
    const starting = player.start();
    player.stop();
    assert.strictEqual(closed, 0, 'hung up on a bus that had not answered');
    answer(1);
    await starting;
    assert.strictEqual(closed, 1, 'the withdrawn player kept its connection');
    assert.strictEqual(player.started, false);
  },

  'the bus connection is not handed to child processes'() {
    const { nodeSocketAddress } = require('../services/session-bus');
    assert.strictEqual(
      nodeSocketAddress('unix:path=/run/user/1000/bus,guid=ab'),
      'unix:socket=/run/user/1000/bus,guid=ab'
    );
    assert.strictEqual(nodeSocketAddress('unix:abstract=/tmp/x'), 'unix:abstract=/tmp/x');
  },

  'the wire carries the app both ways'() {
    const written = [];
    const service = new EventEmitter();
    Object.setPrototypeOf(service, CompanionService.prototype);
    service.clients = new Set([
      { handshakeDone: true, destroyed: false, write: (b) => written.push(Buffer.from(b)) },
    ]);
    service.requestMediaState();
    service.sendMediaCommand('pause', undefined, 'a.one');
    service.sendMediaCommand('pause');
    const [ask, named, plain] = written.map((b) => protocol.decode(b).payload);
    assert.strictEqual(ask.perApp, true, 'the phone is not told about several players');
    assert.strictEqual(named.pkg, 'a.one');
    assert.ok(!('pkg' in plain));

    const seen = [];
    service.on('media-state', (state, name) => seen.push([state.pkg, state.perApp, name]));
    service.on('media-off', (off) => seen.push(off.pkg));
    const from = { deviceName: 'Reno' };
    const route = (type, payload) => CompanionService.routeMedia(service, { type, payload }, from);
    route(protocol.TYPES.MEDIA_STATE, track('a.one', 'A'));
    route(protocol.TYPES.MEDIA_OFF, protocol.buildMediaOff('a.one'));
    route(protocol.TYPES.MEDIA_OFF, {});
    assert.deepStrictEqual(seen, [['a.one', true, 'Reno'], 'a.one']);
  },
};

console.log('mpris players:');
(async () => {
  for (const [name, check] of Object.entries(checks)) {
    await check();
    console.log(`  ok  ${name}`);
  }
})().catch((e) => {
  console.error(e);
  process.exit(1);
});
