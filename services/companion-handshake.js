'use strict';

/**
 * The HELLO handshake, shared by every socket that has to know which phone is
 * on the other end.
 *
 * It lives here rather than inside a service because there are now two of them:
 * the control channel, and the video socket screen mirroring opens. Trust is
 * the part of this app with the most expensive failure mode, so there is one
 * implementation and both callers use it - not two copies that drift.
 *
 * The caller supplies the pieces that differ between them through `host`:
 *
 *   host.pairedDevices        the store, keyed by device id
 *   host.isPairingCodeValid   the code on screen, while pairing is open
 *   host.wrongPairingCode()   optional, counts a wrong code against the limit
 *   host.savePairedDevices()  persist after a change
 *   host.pcId, host.fingerprint   what goes back in the ack
 *   host.onPaired(device, socket)  the caller's own bookkeeping
 *   host.logLine(text)        optional, for the caller's own log
 *
 * `allowPairing` is the one behavioural difference: a brand new phone may pair
 * on the control channel, but the video socket only ever inherits a pairing that
 * already exists. Nothing about the video port is worth a code exchange, and
 * turning it on there would double the places a pairing can be abused.
 */

const protocol = require('./companion-protocol');

/** Writes one JSON message to a socket. */
function send(socket, type, payload, id = 'hs') {
  socket.write(
    protocol.encode({
      version: protocol.PROTOCOL_VERSION,
      type,
      id,
      ts: Date.now(),
      payload,
    })
  );
}

/** How long a refused phone gets to hang up before it is cut off. */
const REFUSED_LINGER_MS = 2000;

/**
 * Refuses the connection: the phone is told why, and the socket is closed.
 *
 * `refused` tells the reader to drop whatever else arrives, or one connection
 * could carry any number of guesses. end() rather than destroy(), so that the
 * reason is flushed; the timer is for a peer that never closes its side.
 */
function refuse(socket, reason) {
  socket.refused = true;
  send(socket, protocol.TYPES.HELLO_ERROR, { reason });
  socket.end();
  const timer = setTimeout(() => socket.destroy(), REFUSED_LINGER_MS);
  if (timer.unref) timer.unref();
}

/** The value when it is a string, else ''. */
function text(value) {
  return typeof value === 'string' ? value : '';
}

/**
 * Whether this hello may create a pairing.
 *
 * Without a secret to store there is nothing to pair, whatever the code says,
 * so the code is not even looked at. That matters: a phone this computer has
 * forgotten keeps redialling with an old code and no secret, and must not use
 * up the attempts of the phone the user is trying to pair.
 */
function mayPair(host, payload, allowPairing) {
  if (!allowPairing || !text(payload.secret)) return false;
  if (host.isPairingCodeValid(payload.code)) return true;
  if (payload.code && typeof host.wrongPairingCode === 'function') host.wrongPairingCode();
  return false;
}

/**
 * Handles a HELLO. Returns true when the socket is now trusted.
 *
 * A phone that is already paired must prove it still holds the secret from the
 * pairing: a device id alone leaks through logs and backups, and a leaked id
 * would otherwise hand over the whole clipboard.
 */
function handleHello(host, socket, message, options = {}) {
  const allowPairing = options.allowPairing !== false;
  const say = (text) => {
    if (typeof host.logLine === 'function') host.logLine(text);
  };

  // Everything here was typed by a stranger: a field that is not a string is
  // treated as missing, because even printing one can throw.
  const deviceId = text(message.payload.deviceId);
  const deviceName = text(message.payload.deviceName) || 'Phone';
  if (!deviceId || deviceId === '__proto__') {
    refuse(socket, protocol.REASONS.BAD_FINGERPRINT);
    return false;
  }

  const paired = Object.hasOwn(host.pairedDevices, deviceId) && host.pairedDevices[deviceId];

  if (paired) {
    const secret = paired.secret ? Buffer.from(paired.secret, 'base64') : null;
    const proof = message.payload.proof;
    const nonce = message.payload.nonce;
    const proofIsValid =
      secret && proof && protocol.verifyProof(secret, deviceId, nonce, proof);

    if (proofIsValid) {
      say(`recognized returning paired device: ${deviceName} (${deviceId})`);
      return finish(host, socket, message, deviceId, deviceName, false);
    }

    // A phone that lost its secret - or one paired before the secret existed -
    // can pair again while the user has pairing open, like a new one.
    const canRePair = mayPair(host, message.payload, allowPairing);
    if (!canRePair) {
      console.log(
        `[companion] refusing ${deviceName} (${deviceId}): no valid proof of possession`
      );
      refuse(socket, protocol.REASONS.AUTH_FAILED);
      return false;
    }

    if (!remember(host, deviceId, deviceName, message.payload.secret)) {
      // The secret could not be persisted: trusting this socket would stage
      // a pairing that silently vanishes on restart.
      say(`pairing ${deviceName} (${deviceId}) NOT persisted; refusing`);
      refuse(socket, protocol.REASONS.AUTH_FAILED);
      return false;
    }
    say(`re-paired ${deviceName} (${deviceId}) with the live code`);
    return finish(host, socket, message, deviceId, deviceName, true);
  }

  // A device nobody has seen before.
  const canPair = mayPair(host, message.payload, allowPairing);
  if (!canPair) {
    console.log(
      `[companion] refusing connection from ${socket.clientIp}: not paired, and pairing is ` +
        `${allowPairing ? 'not open (no valid code)' : 'not allowed on this socket'}`
    );
    refuse(socket, allowPairing ? protocol.REASONS.BAD_CODE : protocol.REASONS.AUTH_FAILED);
    return false;
  }

  if (!remember(host, deviceId, deviceName, message.payload.secret)) {
    say(`pairing ${deviceName} (${deviceId}) NOT persisted; refusing`);
    refuse(socket, protocol.REASONS.AUTH_FAILED);
    return false;
  }
  say(`newly paired with ${deviceName} (${deviceId})`);
  return finish(host, socket, message, deviceId, deviceName, true);
}

/**
 * Stores a new secret for a device, and lets the host persist it.
 *
 * Returns false (rolling back the in-memory entry) when the host reports
 * the secret could not be saved: a pairing that only lives in RAM would
 * silently vanish on restart while the phone believes it is trusted.
 */
function remember(host, deviceId, deviceName, secret) {
  const previous = host.pairedDevices[deviceId];
  host.pairedDevices[deviceId] = {
    deviceId,
    deviceName,
    pairedAt: Date.now(),
    secret,
  };
  if (typeof host.savePairedDevices === 'function' && host.savePairedDevices() === false) {
    if (previous) host.pairedDevices[deviceId] = previous;
    else delete host.pairedDevices[deviceId];
    return false;
  }
  return true;
}

/** Marks the socket trusted and answers with the ack. */
function finish(host, socket, message, deviceId, deviceName, isNew) {
  socket.handshakeDone = true;
  socket.deviceId = deviceId;
  socket.deviceName = deviceName;

  send(socket, protocol.TYPES.HELLO_ACK, {
    sessionId: 's-' + Date.now(),
    pcId: host.pcId,
    pcName: host.pcName || '',
    fingerprint: host.fingerprint,
    nonce: message.payload.nonce,
  });

  if (typeof host.onPaired === 'function') {
    host.onPaired({ deviceId, deviceName, ip: socket.clientIp, isNew }, socket);
  }
  return true;
}

module.exports = { handleHello };
