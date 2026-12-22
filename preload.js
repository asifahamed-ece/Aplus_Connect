const { contextBridge, ipcRenderer, webUtils } = require('electron');

contextBridge.exposeInMainWorld('api', {
  // Device & ADB
  getDevices: () => ipcRenderer.invoke('adb:getDevices'),
  getConnectedDevice: () => ipcRenderer.invoke('adb:getConnectedDevice'),
  getDeviceInfo: (id) => ipcRenderer.invoke('adb:getDeviceInfo', id),
  connectWifi: (ip, port) => ipcRenderer.invoke('adb:connectWifi', ip, port),
  pairWifi: (ip, port, code) => ipcRenderer.invoke('adb:pairWifi', ip, port, code),
  enableTcpip: (id, port) => ipcRenderer.invoke('adb:enableTcpip', id, port),
  disconnectDevice: (target) => ipcRenderer.invoke('adb:disconnectDevice', target),

  // Scrcpy Screen Cast
  startMirroring: (deviceId, options) => ipcRenderer.invoke('scrcpy:start', deviceId, options),
  stopMirroring: () => ipcRenderer.invoke('scrcpy:stop'),
  getMirroringStatus: () => ipcRenderer.invoke('scrcpy:status'),

  // File Transfer
  pushFile: (deviceId, filePath, destDir) => ipcRenderer.invoke('file:push', deviceId, filePath, destDir),
  pullFile: (deviceId, remotePath, localDir) => ipcRenderer.invoke('file:pull', deviceId, remotePath, localDir),
  listRecentPhotos: (deviceId) => ipcRenderer.invoke('file:listRecentPhotos', deviceId),
  openFileDialog: () => ipcRenderer.invoke('file:openDialog'),
  cancelTransfer: (transferId) => ipcRenderer.invoke('file:cancel', transferId),
  cancelAllTransfers: () => ipcRenderer.invoke('file:cancelAll'),
  listDirectory: (deviceId, remotePath) => ipcRenderer.invoke('file:listDirectory', deviceId, remotePath),
  deletePath: (deviceId, remotePath) => ipcRenderer.invoke('file:delete', deviceId, remotePath),
  makeDirectory: (deviceId, remotePath) => ipcRenderer.invoke('file:mkdir', deviceId, remotePath),
  searchFiles: (deviceId, query) => ipcRenderer.invoke('file:search', deviceId, query),
  listRecentFiles: (deviceId) => ipcRenderer.invoke('file:recent', deviceId),
  openLocalFile: (localPath) => ipcRenderer.invoke('file:openLocal', localPath),
  confirmAction: (options) => ipcRenderer.invoke('ui:confirm', options),

  // Clipboard & Notifications
  setClipboardSync: (enabled) => ipcRenderer.invoke('clipboard:toggle', enabled),
  getClipboardStatus: () => ipcRenderer.invoke('clipboard:getStatus'),
  getClipboardHistory: () => ipcRenderer.invoke('clipboard:getHistory'),
  clearClipboardHistory: () => ipcRenderer.invoke('clipboard:clearHistory'),
  sendToPhoneClipboard: (text) => ipcRenderer.invoke('clipboard:sendToPhone', text),
  getNotificationHistory: () => ipcRenderer.invoke('notifications:getHistory'),
  clearNotificationHistory: () => ipcRenderer.invoke('notifications:clearHistory'),
  dismissNotification: (id) => ipcRenderer.invoke('notifications:dismiss', id),

  // Companion
  getCompanionInfo: () => ipcRenderer.invoke('companion:getInfo'),
  startCompanion: (port) => ipcRenderer.invoke('companion:start', port),
  stopCompanion: () => ipcRenderer.invoke('companion:stop'),

  // The kill switch. Off means this computer stops listening entirely; the
  // phone is told why, so it keeps looking for it instead of giving up.
  getCompanionEnabled: () => ipcRenderer.invoke('companion:getEnabled'),
  setCompanionEnabled: (enabled) => ipcRenderer.invoke('companion:setEnabled', enabled === true),

  // A pairing code exists only between these two calls, and the code arrives
  // through onCompanionPairingCode.
  openPairing: () => ipcRenderer.invoke('companion:openPairing'),
  closePairing: () => ipcRenderer.invoke('companion:closePairing'),
  sendFileToPhone: (filePath) => ipcRenderer.invoke('companion:sendFile', filePath),
  pickAndSendFileToPhone: () => ipcRenderer.invoke('companion:pickAndSendFile'),
  setCompanionDestinationDir: (dir) => ipcRenderer.invoke('companion:setDestinationDir', dir),
  selectCompanionDestinationDir: () => ipcRenderer.invoke('companion:selectDestinationDir'),
  openCompanionDestinationDir: () => ipcRenderer.invoke('companion:openDestinationDir'),

  // The phone's own storage, over the companion channel. `path` is a folder
  // relative to the phone's storage root, as the phone handed it out; '' is
  // that root. Searching covers every folder the phone has granted access to.
  // `fresh` asks the phone to re-walk its storage first; only the Refresh
  // button passes it, because a keystroke must not pay for a walk.
  listPhoneFiles: (path) => ipcRenderer.invoke('companion:listFiles', path),
  searchPhoneFiles: (query, fresh) => ipcRenderer.invoke('companion:searchFiles', query, fresh === true),
  downloadPhoneFile: (path) => ipcRenderer.invoke('companion:downloadFile', path),
  openPhoneFile: (path) => ipcRenderer.invoke('companion:openFile', path),

  // Hangs up on the phone over the companion channel. The phone is told this
  // was deliberate, so it stops retrying until the user reconnects it.
  disconnectCompanion: () => ipcRenderer.invoke('companion:disconnect'),

  // Screen mirroring over the companion channel. Separate from startMirroring
  // above, which is the scrcpy/ADB path and needs developer options.
  startCompanionMirror: () => ipcRenderer.invoke('mirror:start'),
  stopCompanionMirror: () => ipcRenderer.invoke('mirror:stop'),
  getCompanionMirror: () => ipcRenderer.invoke('mirror:info'),
  onMirrorState: (callback) => ipcRenderer.on('event:mirror-state', (_, data) => callback(data)),
  onMirrorFrame: (callback) => ipcRenderer.on('event:mirror-frame', (_, data) => callback(data)),

  // System & Window
  minimizeWindow: () => ipcRenderer.send('window:minimize'),
  toggleMaximize: () => ipcRenderer.send('window:maximize'),
  closeWindow: () => ipcRenderer.send('window:close'),
  getPathForFile: (file) => webUtils.getPathForFile(file),

  // Event Listeners
  onDeviceConnected: (callback) => ipcRenderer.on('event:device-connected', (_, data) => callback(data)),
  onDeviceDisconnected: (callback) => ipcRenderer.on('event:device-disconnected', (_, data) => callback(data)),
  onTelemetryUpdated: (callback) => ipcRenderer.on('event:telemetry-updated', (_, data) => callback(data)),
  onMirrorStarted: (callback) => ipcRenderer.on('event:mirror-started', (_, data) => callback(data)),
  onMirrorStopped: (callback) => ipcRenderer.on('event:mirror-stopped', (_, data) => callback(data)),
  onNotificationReceived: (callback) => ipcRenderer.on('event:notification-received', (_, data) => callback(data)),
  onTransferProgress: (callback) => ipcRenderer.on('event:transfer-progress', (_, data) => callback(data)),

  // Errors the main process needs to surface in the window (a file that would
  // not open, a phone that would not send). One channel, so a failure the user
  // cannot see in a transfer row still reaches them.
  onToast: (callback) => ipcRenderer.on('event:toast', (_, data) => callback(data)),

  // The tray asks for a page by name ("files"). main.js already sends this;
  // nothing listened, so "Open File Drop" opened the window and stayed put.
  onNavigate: (callback) => ipcRenderer.on('route:navigate', (_, view) => callback(view)),
  onClipboardStatus: (callback) => ipcRenderer.on('event:clipboard-status', (_, data) => callback(data)),
  onClipboardSynced: (callback) => ipcRenderer.on('event:clipboard-synced', (_, data) => callback(data)),
  onClipboardHistory: (callback) => ipcRenderer.on('event:clipboard-history', (_, data) => callback(data)),
  onCompanionStatus: (callback) => ipcRenderer.on('event:companion-status', (_, data) => callback(data)),
  onCompanionDeviceInfo: (callback) => ipcRenderer.on('event:companion-device-info', (_, data) => callback(data)),
  onCompanionEnabled: (callback) => ipcRenderer.on('event:companion-enabled', (_, data) => callback(data)),
  onCompanionPaired: (callback) => ipcRenderer.on('event:companion-paired', (_, data) => callback(data)),
  onCompanionDisconnected: (callback) => ipcRenderer.on('event:companion-disconnected', (_, data) => callback(data)),
  onCompanionPairingCode: (callback) => ipcRenderer.on('event:companion-pairing-code', (_, data) => callback(data)),
  onCompanionPairingState: (callback) => ipcRenderer.on('event:companion-pairing-state', (_, data) => callback(data))
});
