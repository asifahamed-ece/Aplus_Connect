'use strict';

/**
 * The phone as an MPRIS player.
 *
 * Desktop shells - Caelestia/Quickshell, Waybar, GNOME, KDE - and `playerctl`
 * all speak MPRIS. Publishing the phone's media session as one is what makes
 * the track appear in the shell's media controls and makes those controls work,
 * which is exactly how KDE Connect does it. The app deliberately has no
 * "now playing" panel of its own.
 *
 * Commands are forwarded to the phone as `media-command` messages, and the
 * phone applies them to the session it had when it produced the state.
 */

const { EventEmitter } = require('events');
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { isDeepStrictEqual } = require('util');
const dbus = require('dbus-next');

const { Interface, ACCESS_READ } = dbus.interface;
const { Variant } = dbus;

const BUS_NAME = 'org.mpris.MediaPlayer2.aplusconnect';
const OBJECT_PATH = '/org/mpris/MediaPlayer2';
const ROOT_IFACE = 'org.mpris.MediaPlayer2';
const PLAYER_IFACE = 'org.mpris.MediaPlayer2.Player';
const TRACK_PATH = '/com/aplusconnect/track/1';

/**
 * The MPRIS metadata dictionary for a phone state.
 *
 * Pure on purpose: the check script proves the mapping without a session bus.
 * A missing state means "nothing playing", so only the track id is present.
 */
function toMetadata(state, trackPath = TRACK_PATH) {
  const metadata = { 'mpris:trackid': new Variant('o', trackPath) };
  if (!state) return metadata;
  if (state.title) metadata['xesam:title'] = new Variant('s', state.title);
  if (state.artist) metadata['xesam:artist'] = new Variant('as', [state.artist]);
  if (state.album) metadata['xesam:album'] = new Variant('s', state.album);
  if (state.durationMs > 0) {
    // MPRIS lengths and positions are microseconds, as signed 64 bit integers.
    metadata['mpris:length'] = new Variant('x', BigInt(Math.round(state.durationMs * 1000)));
  }
  if (state.artUrl) metadata['mpris:artUrl'] = new Variant('s', state.artUrl);
  return metadata;
}

/** The MPRIS PlaybackStatus string for a phone state. */
function playbackStatus(state) {
  if (!state) return 'Stopped';
  return state.playing ? 'Playing' : 'Paused';
}

/**
 * Whether a RequestName reply leaves us able to publish the player.
 *
 * 1 = primary owner, 4 = already owner, and 2 = queued behind a connection that
 * is going away. Reply 2 used to be treated as a failure, which left `started`
 * false: the name was later acquired, but PropertiesChanged was never emitted,
 * so a shell showed the first track forever. 3 means someone else owns it and
 * is not leaving, so there is nothing to publish to.
 */
function canPublish(reply) {
  return reply === 1 || reply === 2 || reply === 4;
}

/**
 * Writes a cover to a cache file and returns its file:// URL.
 *
 * MPRIS points at the art with `mpris:artUrl`, so the bitmap has to exist
 * somewhere the shell can read. It is content-addressed, so the same cover is
 * only written once no matter how often the track is re-announced.
 */
function saveArt(base64) {
  // The user's cache directory, not /tmp: a reboot would wipe the covers and
  // the shell would lose the art until the next track change.
  const cacheRoot = process.env.XDG_CACHE_HOME || path.join(os.homedir(), '.cache');
  const dir = path.join(cacheRoot, 'aplus-connect', 'art');
  try {
    fs.mkdirSync(dir, { recursive: true });
    const hash = crypto.createHash('sha256').update(base64).digest('hex').slice(0, 16);
    const file = path.join(dir, `${hash}.jpg`);
    if (!fs.existsSync(file)) {
      // Write to a temp file and rename into place: a mid-write failure
      // (disk full) must never leave a truncated .jpg that existsSync then
      // treats as cached forever.
      const tmp = `${file}.tmp-${process.pid}`;
      fs.writeFileSync(tmp, Buffer.from(base64, 'base64'));
      fs.renameSync(tmp, file);
    }
    return `file://${file}`;
  } catch (e) {
    console.error(`[mpris] could not cache artwork: ${e.message}`);
    return null;
  }
}

class RootInterface extends Interface {
  constructor(service) {
    super(ROOT_IFACE);
    this.service = service;
  }

  get Identity() {
    return 'A+ Connect';
  }

  get DesktopEntry() {
    return 'aplusconnect';
  }

  get CanQuit() {
    return false;
  }

  get CanRaise() {
    return false;
  }

  get CanSetFullscreen() {
    return false;
  }

  get Fullscreen() {
    return false;
  }

  set Fullscreen(_value) {}

  get HasTrackList() {
    return false;
  }

  get SupportedUriSchemes() {
    return [];
  }

  get SupportedMimeTypes() {
    return [];
  }

  Raise() {}

  Quit() {}
}

RootInterface.configureMembers({
  properties: {
    Identity: { signature: 's', access: ACCESS_READ },
    DesktopEntry: { signature: 's', access: ACCESS_READ },
    CanQuit: { signature: 'b', access: ACCESS_READ },
    CanRaise: { signature: 'b', access: ACCESS_READ },
    CanSetFullscreen: { signature: 'b', access: ACCESS_READ },
    Fullscreen: { signature: 'b', access: ACCESS_READ },
    HasTrackList: { signature: 'b', access: ACCESS_READ },
    SupportedUriSchemes: { signature: 'as', access: ACCESS_READ },
    SupportedMimeTypes: { signature: 'as', access: ACCESS_READ },
  },
  methods: {
    Raise: { inSignature: '', outSignature: '' },
    Quit: { inSignature: '', outSignature: '' },
  },
});

class PlayerInterface extends Interface {
  constructor(service) {
    super(PLAYER_IFACE);
    this.service = service;
  }

  get PlaybackStatus() {
    return playbackStatus(this.service.state);
  }

  get Metadata() {
    return toMetadata(this.service.state);
  }

  get Position() {
    return BigInt(Math.round(this.service.positionMs() * 1000));
  }

  get Rate() {
    return 1.0;
  }

  set Rate(_value) {}

  get MinimumRate() {
    return 1.0;
  }

  get MaximumRate() {
    return 1.0;
  }

  get Volume() {
    return 1.0;
  }

  set Volume(_value) {}

  // A phone session is always controllable while it exists, and never while it
  // does not: a shell greys its buttons out on these.
  get CanControl() {
    return true;
  }

  get CanPlay() {
    return Boolean(this.service.state);
  }

  get CanPause() {
    return Boolean(this.service.state);
  }

  get CanGoNext() {
    return Boolean(this.service.state);
  }

  get CanGoPrevious() {
    return Boolean(this.service.state);
  }

  get CanSeek() {
    return Boolean(this.service.state);
  }

  Play() {
    this.service.command('play');
  }

  Pause() {
    this.service.command('pause');
  }

  PlayPause() {
    this.service.command('toggle');
  }

  Stop() {
    this.service.command('stop');
  }

  Next() {
    this.service.command('next');
  }

  Previous() {
    this.service.command('previous');
  }

  /** MPRIS gives a relative offset in microseconds. */
  Seek(offset) {
    this.service.seekBy(Number(offset));
  }

  /** MPRIS gives an absolute position in microseconds. */
  SetPosition(_trackId, position) {
    this.service.seekTo(Number(position));
  }

  /** The signal the spec requires after a seek. */
  Seeked(position) {
    return [BigInt(position)];
  }
}

PlayerInterface.configureMembers({
  properties: {
    PlaybackStatus: { signature: 's', access: ACCESS_READ },
    Metadata: { signature: 'a{sv}', access: ACCESS_READ },
    Position: { signature: 'x', access: ACCESS_READ },
    Rate: { signature: 'd', access: ACCESS_READ },
    MinimumRate: { signature: 'd', access: ACCESS_READ },
    MaximumRate: { signature: 'd', access: ACCESS_READ },
    Volume: { signature: 'd', access: ACCESS_READ },
    CanControl: { signature: 'b', access: ACCESS_READ },
    CanPlay: { signature: 'b', access: ACCESS_READ },
    CanPause: { signature: 'b', access: ACCESS_READ },
    CanGoNext: { signature: 'b', access: ACCESS_READ },
    CanGoPrevious: { signature: 'b', access: ACCESS_READ },
    CanSeek: { signature: 'b', access: ACCESS_READ },
  },
  methods: {
    Play: { inSignature: '', outSignature: '' },
    Pause: { inSignature: '', outSignature: '' },
    PlayPause: { inSignature: '', outSignature: '' },
    Stop: { inSignature: '', outSignature: '' },
    Next: { inSignature: '', outSignature: '' },
    Previous: { inSignature: '', outSignature: '' },
    Seek: { inSignature: 'x', outSignature: '' },
    SetPosition: { inSignature: 'ox', outSignature: '' },
  },
  signals: {
    Seeked: { signature: 'x' },
  },
});

const CHANGED_PROPERTIES = [
  'PlaybackStatus',
  'Metadata',
  'Position',
  'CanPlay',
  'CanPause',
  'CanGoNext',
  'CanGoPrevious',
  'CanSeek',
];

/**
 * The properties worth announcing, comparing what the shell already has.
 *
 * MPRIS has no separate "the clock moved" signal: `Position` is read on demand,
 * so a tick only has to say that the position is new. Metadata is different -
 * a shell rebuilds its whole media panel, cover decode included, whenever it
 * arrives. Re-sending an unchanged track every second is what made play/pause
 * and the artwork flicker, so a property is only included when its value
 * actually differs from the last announcement.
 *
 * @param previous the values last announced, or null for the first time
 * @param current the values now
 */
function changedProperties(previous, current) {
  const changed = {};
  for (const name of CHANGED_PROPERTIES) {
    const value = current[name];
    // Undefined is not a value a variant can carry; leaving it out means the
    // shell keeps whatever it has, which is what a missing field should do.
    if (value === undefined) continue;
    if (previous && sameValue(previous[name], value)) continue;
    changed[name] = value;
  }
  return changed;
}

/**
 * Whether two property values are the same, by value rather than by identity.
 *
 * Metadata is a fresh dictionary on every read, so identity always differs and
 * a naive comparison would announce the track on every tick. `util.isDeepStrictEqual`
 * is used rather than JSON because `mpris:length` is a BigInt, which
 * `JSON.stringify` refuses to serialize at all.
 */
function sameValue(a, b) {
  if (a === b) return true;
  if (a === null || b === null) return false;
  if (typeof a !== 'object' || typeof b !== 'object') return false;
  return isDeepStrictEqual(a, b);
}

class MprisService extends EventEmitter {
  constructor() {
    super();
    this.bus = null;
    this.player = null;
    this.state = null;
    this.artUrl = null;
    this.artKey = null;
    this.artTitle = null;
    // What the shell currently holds, so a tick only announces what moved.
    this.announced = null;
    this.positionAt = Date.now();
    this.started = false;
  }

  async start() {
    if (this.started) return;
    try {
      this.bus = dbus.sessionBus();
      this.bus.on('error', (err) => console.error('[mpris] bus error:', err.message));

      const root = new RootInterface(this);
      this.player = new PlayerInterface(this);
      this.bus.export(OBJECT_PATH, root);
      this.bus.export(OBJECT_PATH, this.player);

      const reply = await this.bus.requestName(BUS_NAME, 0);
      if (!canPublish(reply)) {
        console.log(`[mpris] could not own ${BUS_NAME} (request returned ${reply})`);
        return;
      }
      this.started = true;
      if (reply === 2)
        console.log(`[mpris] queued for ${BUS_NAME}; will publish once the old owner exits`);
      else console.log(`[mpris] publishing the phone as ${BUS_NAME}`);
    } catch (e) {
      // A desktop with no session bus simply does not get the player.
      console.error('[mpris] could not publish the player:', e.message);
    }
  }

  /** Takes a state from the phone and tells every listener about it. */
  update(state) {
    // An empty or malformed frame means the phone has nothing to show. Withdraw
    // the player rather than throwing on the first field access.
    if (!state) {
      this.clear();
      return;
    }
    const key = `${state.title}|${state.artist}|${state.album}`;
    if (state.art) {
      this.artUrl = saveArt(state.art);
      this.artKey = key;
      this.artTitle = state.title;
    } else if (state.artCleared) {
      // The phone looked for a cover for this track and there is none. Only
      // the phone can say that: a change in the text is not evidence, because
      // a player fills in the artist and the album a moment after the title.
      this.artUrl = null;
      this.artKey = key;
      this.artTitle = state.title;
    } else if (this.artUrl && this.artTitle !== state.title) {
      // A cover belongs to the track that sent it, and the phone sends one
      // only when it changes. A different title with no cover in hand means
      // the art we still hold is the previous song's: showing the wrong cover
      // is worse than showing none, and the phone's own art arrives within a
      // few seconds. The artist and album are deliberately not part of this
      // test - they land after the title on the same track, and blanking a
      // correct cover for them is the flicker this guard exists to avoid.
      this.artUrl = null;
      this.artKey = null;
      this.artTitle = null;
    }
    // Otherwise the cover we have stays. Wiping it because the text moved
    // would blank artwork that is already correct, and the phone would not
    // send it again for a while - which is the long reload the user sees.
    this.state = { ...state, artUrl: this.artUrl };
    this.positionAt = Date.now();
    this.publishChanged();
  }

  /**
   * The position now, in milliseconds.
   *
   * The phone sends its position once a second, so the last one it sent is
   * already a moment old. Advancing it by the time since then is what makes
   * the clock in the shell smooth, and what makes a relative seek land where
   * the user asked instead of where the track was a second ago.
   */
  positionMs() {
    const state = this.state;
    if (!state) return 0;
    if (!state.playing) return state.positionMs;
    const elapsed = Date.now() - this.positionAt;
    return state.positionMs + Math.max(0, elapsed);
  }

  /** The phone went away: stop claiming something is playing. */
  clear() {
    this.state = null;
    this.artUrl = null;
    this.artKey = null;
    this.artTitle = null;
    // The shell is being told the player is empty, so nothing is announced
    // twice when a track comes back.
    this.announced = null;
    this.publishChanged();
  }

  stop() {
    try {
      if (this.started && this.bus) this.bus.unexport(OBJECT_PATH);
    } catch (e) {
      console.error('[mpris] could not withdraw the player:', e.message);
    }
    this.started = false;
    this.player = null;
  }

  /** Sends a command to the phone, through the companion channel. */
  command(name) {
    console.log(`[mpris] command ${name}`);
    this.emit('command', name, undefined);
  }

  seekTo(positionMicroseconds) {
    if (!this.state) return;
    const positionMs = Math.max(0, Math.round(positionMicroseconds / 1000));
    console.log(
      `[mpris] seek to ${positionMs} ms (the shell sees ${Math.round(this.positionMs())} ms)`,
    );
    this.emit('command', 'seek', positionMs);
  }

  seekBy(offsetMicroseconds) {
    if (!this.state) return;
    console.log(`[mpris] seek by ${offsetMicroseconds} us`);
    const target = this.positionMs() * 1000 + offsetMicroseconds;
    this.seekTo(target);
  }

  publishChanged() {
    if (!this.started || !this.player) return;
    const current = {};
    for (const name of CHANGED_PROPERTIES) current[name] = this.player[name];
    // Only what the shell does not already have. A one-second position tick
    // carries nothing but Position, so a playing track is not re-announced -
    // and its cover is not decoded - sixty times a minute.
    const changed = changedProperties(this.announced, current);
    this.announced = current;
    if (Object.keys(changed).length === 0) return;
    try {
      Interface.emitPropertiesChanged(this.player, changed);
    } catch (e) {
      console.error('[mpris] could not announce the change:', e.message);
    }
  }
}

module.exports = {
  MprisService,
  toMetadata,
  playbackStatus,
  canPublish,
  changedProperties,
  saveArt,
  BUS_NAME,
  OBJECT_PATH,
};