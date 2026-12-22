'use strict';

/**
 * Ends pairing when the window showing the code stops showing it.
 *
 * The renderer closes pairing when its dialog closes, but it cannot be relied
 * on when it is itself hidden, reloaded or gone, so the main process watches.
 */
function endPairingWithWindow(window, companion) {
  const end = () => companion.closePairing('window');
  for (const event of ['hide', 'minimize', 'closed']) window.on(event, end);
  window.webContents.on('render-process-gone', end);
  window.webContents.on('did-start-navigation', (details) => {
    if (details.isMainFrame && !details.isSameDocument) end();
  });
}

module.exports = { endPairingWithWindow };
