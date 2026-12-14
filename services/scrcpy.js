const { spawn, execFile } = require('child_process');
const EventEmitter = require('events');

class ScrcpyService extends EventEmitter {
  constructor(scrcpyPath = 'scrcpy', adbPath = 'adb') {
    super();
    this.scrcpyPath = scrcpyPath;
    this.adbPath = adbPath;
    this.process = null;
    this.deviceId = null;
    this.isRunning = false;
    this.stopping = false;
  }

  start(deviceId, options = {}) {
    if (this.isRunning) {
      return { success: false, message: 'Screen mirror is already running' };
    }

    const {
      // `--turn-screen-off` blanks the phone while casting. It is opt-in here
      // because it is the pair with --power-off-on-close that used to leave the
      // phone stuck on a black screen after stopping.
      turnScreenOff = false,
      stayAwake = true,
      maxFps = 60,
      bitRate = '16M',
      maxSize = 0, // 0 = native resolution
      audio = true,
      windowTitle = 'OPPO Reno 14 5G - A+ Connect',
      alwaysOnTop = false,
      fullscreen = false
    } = options;

    const args = [];

    // Target specific device if provided
    if (deviceId) {
      args.push('-s', deviceId);
    }

    // ColorOS Touch & Keyboard Bypass (UHID mode)
    // Simulates physical USB HID endpoints via Linux kernel /dev/uhid,
    // completely bypassing ColorOS permission monitoring and touch drop filters.
    args.push('--keyboard=uhid');
    args.push('--mouse=uhid');

    // Use hardware H.265 encoder for lower latency on MediaTek Dimensity
    args.push('--video-codec=h265');
    args.push('--video-encoder=c2.mtk.hevc.encoder');

    // Performance & Quality
    if (maxFps) args.push(`--max-fps=${maxFps}`);
    if (bitRate) args.push(`--video-bit-rate=${bitRate}`);
    if (maxSize > 0) args.push(`--max-size=${maxSize}`);

    // Power & Screen Management
    if (turnScreenOff) args.push('--turn-screen-off');
    if (stayAwake) args.push('--stay-awake');

    // Audio streaming
    if (!audio) {
      args.push('--no-audio');
    } else {
      args.push('--audio-buffer=40');
      args.push('--audio-codec=opus');
    }

    // Window configuration
    args.push(`--window-title=${windowTitle}`);
    if (alwaysOnTop) args.push('--always-on-top');
    if (fullscreen) args.push('--fullscreen');

    // NOTE: deliberately no --power-off-on-close. That flag powers the phone
    // display off when the client exits, and when we stop with SIGTERM the
    // phone was left on a black screen (and then dropped off Wi-Fi ADB).

    // Clipboard synchronization is enabled by default in scrcpy 5.x
    // Auto-syncs between Linux X11/Wayland clipboard and Android clipboard

    console.log('Launching scrcpy with args:', args.join(' '));

    try {
      this.process = spawn(this.scrcpyPath, args, {
        env: {
          ...process.env,
          // SDL performance hints for smoother cursor handling
          SDL_VIDEO_X11_NET_WM_BYPASS_COMPOSITOR: '0',
          SDL_MOUSE_RELATIVE_MODE_CENTER: '1',
          SDL_VIDEO_MINIMIZE_ON_FOCUS_LOSS: '0',
          // Force hardware rendering
          SDL_RENDER_DRIVER: 'opengl',
          SDL_RENDER_VSYNC: '0'
        }
      });

      this.isRunning = true;
      this.deviceId = deviceId || null;
      this.stopping = false;
      this._stopWaiters = [];
      this.emit('started', { deviceId, args });

      // Capture this session's process: stop()+start() can replace
      // this.process before the old child's 'close' arrives, and that stale
      // close must not clear the new session's state (finding 11).
      const proc = this.process;
      const procDevice = deviceId || null;

      proc.stdout.on('data', (data) => {
        const text = data.toString();
        this.emit('log', text);
      });

      proc.stderr.on('data', (data) => {
        const text = data.toString();
        this.emit('error-log', text);
      });

      proc.on('close', (code) => {
        // Always wake stop() waiters for THIS specific process
        const waiters = proc._stopWaiters || [];
        proc._stopWaiters = [];
        for (const resolve of waiters) resolve({ code });

        // Restore the device whenever this process ends, unless a newer
        // session has already started on the same device. The
        // `this.process === proc` arm is the natural-exit case (user closed
        // the scrcpy window / phone unplugged): the process is still current
        // here and stop() was never called, so without it stay-awake strands.
        if (this.process === proc || !this.process || this.deviceId !== procDevice) {
          this.restoreDevice(procDevice);
        }

        const isCurrent = this.process === proc;
        if (!isCurrent) return; // stale close: a newer session owns the state (or stop() detached)

        this.isRunning = false;
        this.process = null;
        this.deviceId = null;

        if (!this.stopping) {
          this.stopping = false;
          this.emit('stopped', { code });
        }
      });

      proc.on('error', (err) => {
        const waiters = proc._stopWaiters || [];
        proc._stopWaiters = [];
        for (const resolve of waiters) resolve({ code: -1, error: err });

        if (this.process !== proc) return; // stale error from a previous session
        this.isRunning = false;
        this.process = null;
        // Node throws when an 'error' event has no listener, which would take
        // the whole desktop app down, so the event is only emitted when
        // somebody is listening.
        if (this.listenerCount('error') > 0) this.emit('error', err);
      });

      return { success: true };
    } catch (err) {
      this.isRunning = false;
      this.process = null;
      return { success: false, message: err.message };
    }
  }

  // Wake the display and undo scrcpy's --stay-awake, so stopping a cast can
  // never strand the phone on a black screen.
  restoreDevice(deviceId) {
    if (!deviceId) return;

    const run = (args) => {
      execFile(this.adbPath, ['-s', deviceId, 'shell', ...args], { timeout: 5000 }, () => {});
    };

    // KEYCODE_WAKEUP (224) is a no-op when the screen is already on.
    run(['input', 'keyevent', '224']);
    run(['svc', 'power', 'stayon', 'false']);
  }

  async stop() {
    if (!this.process) return { success: false, message: 'Not running' };

    this.stopping = true;
    const proc = this.process;

    // Detach synchronously (the pre-existing contract callers rely on):
    // stop()+start() back-to-back must work, and the old child's late
    // 'close' is ignored via the identity guard in start().
    this.isRunning = false;
    this.process = null;
    this.deviceId = null;
    this.emit('stopped', { code: 0 });

    // The returned promise resolves when the child actually exits, so the
    // quit path can await it: a SIGTERM-ignoring scrcpy is SIGKILLed before
    // the main process dies (finding 12). Timers are deliberately NOT
    // unref'd — they keep the event loop alive for the escalation to fire.
    const exited = new Promise((resolve) => {
      if (!proc._stopWaiters) proc._stopWaiters = [];
      proc._stopWaiters.push(resolve);
    });

    try {
      proc.kill('SIGTERM');
    } catch {}

    const killTimer = setTimeout(() => {
      try { proc.kill('SIGKILL'); } catch {}
    }, 2500);

    // Bound the wait so a wedged child can never hang shutdown forever.
    const boundTimer = setTimeout(() => {
      try { proc.kill('SIGKILL'); } catch {}
      const waiters = proc._stopWaiters || [];
      proc._stopWaiters = [];
      for (const resolve of waiters) resolve({ code: -1, timeout: true });
    }, 5000);

    let safetyTimer;
    const safety = new Promise((resolve) => {
      safetyTimer = setTimeout(() => resolve({ success: true, timeout: true }), 5500);
    });

    const cleanup = () => {
      clearTimeout(killTimer);
      clearTimeout(boundTimer);
      clearTimeout(safetyTimer);
    };

    return Promise.race([
      exited.then(({ code, timeout }) => {
        cleanup();
        return { success: true, code, timeout: !!timeout };
      }),
      safety.then((res) => {
        cleanup();
        return res;
      }),
    ]);
  }
}

module.exports = ScrcpyService;
