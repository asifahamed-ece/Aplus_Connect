'use strict';

/**
 * The PC's self-signed certificate for the companion TLS server, plus its
 * SHA-256 fingerprint. The phone pins that fingerprint, so it is generated
 * once and reused for every connection.
 */

const { execFileSync } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const DEFAULT_DIR = path.join(
  process.env.HOME || process.env.USERPROFILE || '.',
  '.config',
  'aplus-connect',
  'companion'
);

function ensureCertificate(dir = DEFAULT_DIR) {
  fs.mkdirSync(dir, { recursive: true });

  const certPath = path.join(dir, 'cert.pem');
  const keyPath = path.join(dir, 'key.pem');
  const hasCert = fs.existsSync(certPath);
  const hasKey = fs.existsSync(keyPath);

  if (hasCert !== hasKey) {
    // Regenerating here would change the PC's identity, and the phone pins the
    // fingerprint, so it would refuse every later connection. Say so instead.
    throw new Error(
      `the companion certificate and key are out of step in ${dir}; ` +
        'delete both and pair again'
    );
  }

  if (hasCert) {
    // Re-assert 0600 on every call: installs upgraded from a build that
    // created key.pem world-readable would otherwise keep the loose
    // permissions forever.
    try { fs.chmodSync(keyPath, '600'); } catch (e) {
      console.warn(`[companion-cert] could not set key.pem permissions: ${e.message}`);
    }
  }

  if (!hasCert) {
    try {
      execFileSync('openssl', [
        'req', '-x509', '-newkey', 'rsa:2048', '-nodes',
        '-keyout', keyPath,
        '-out', certPath,
        '-days', '3650',
        // No spaces and no "+" in the subject: OpenSSL 4 parses a space as the
        // end of an RDN and "+" as a multi-valued RDN separator.
        '-subj', '/CN=APlusConnectCompanion',
      ], { stdio: 'ignore' });
    // The private key must not be world-readable: the phone pins the fingerprint,
    // and a readable key would let any local user impersonate this PC to a paired
    // phone. 600 matches the secrecy of an SSH host key.
    try { fs.chmodSync(keyPath, '600'); } catch (e) {
      console.warn(`[companion-cert] could not set key.pem permissions: ${e.message}`);
    }
    } catch (err) {
      throw new Error(
        `could not create the companion certificate: ${err.message}. ` +
          'OpenSSL has to be installed.'
      );
    }
  }

  return { certPath, keyPath, fingerprint: fingerprintOfFile(certPath) };
}

/** SHA-256 of the DER encoded certificate, uppercase colon separated hex. */
function fingerprintOfFile(certPath) {
  const pem = fs.readFileSync(certPath, 'utf8');
  const der = Buffer.from(
    pem.replace(/-----(BEGIN|END) CERTIFICATE-----/g, '').replace(/\s+/g, ''),
    'base64'
  );
  return fingerprintOfDer(der);
}

function fingerprintOfDer(der) {
  return crypto
    .createHash('sha256')
    .update(der)
    .digest('hex')
    .toUpperCase()
    .replace(/(..)(?=.)/g, '$1:');
}

module.exports = { ensureCertificate, fingerprintOfDer, DEFAULT_DIR };
