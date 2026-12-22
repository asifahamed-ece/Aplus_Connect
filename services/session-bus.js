'use strict';

/**
 * A connection to the session bus over an ordinary Node socket.
 *
 * Left to itself dbus-next opens `unix:path=` addresses with its native socket
 * module, and that socket is inherited by every program the app starts. The adb
 * server outlives the app, so it kept the connection - and with it a media
 * player nobody answers for, which hangs whatever asks it something. Node's own
 * sockets are closed in child processes; `unix:socket=` selects them.
 */

const dbus = require('dbus-next');

function nodeSocketAddress(address) {
  return address.replace(/(^|;)unix:path=/g, '$1unix:socket=');
}

function sessionBus() {
  const address = process.env.DBUS_SESSION_BUS_ADDRESS;
  return dbus.sessionBus(address ? { busAddress: nodeSocketAddress(address) } : undefined);
}

module.exports = { sessionBus, nodeSocketAddress };
