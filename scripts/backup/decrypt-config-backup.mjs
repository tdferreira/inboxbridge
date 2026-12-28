// Offline recovery only. Never send the private key to the InboxBridge server.
import { constants, createDecipheriv, createHash, createPrivateKey, createPublicKey, decapsulate, privateDecrypt } from 'node:crypto'
import { closeSync, constants as fsFlags, fstatSync, openSync, readFileSync, writeFileSync } from 'node:fs'
import { basename } from 'node:path'
import { pathToFileURL } from 'node:url'

const FORMAT = 'inboxbridge-encrypted-config-backup-v2'
const ALGORITHM = 'ML-KEM-768 + AES-256-GCM'

export function decryptBackup(backup, pem) {
  const key = createPrivateKey(pem)
  const fingerprint = createHash('sha256').update(createPublicKey(key).export({ type: 'spki', format: 'der' })).digest('base64url')
  if (fingerprint !== backup.publicKeyFingerprint) throw new Error('The private key does not match the backup recipient.')
  let dataKey
  let aad
  if (backup.format === FORMAT && backup.algorithm === ALGORITHM && key.asymmetricKeyType === 'ml-kem-768') {
    if (backup.encryptedKey != null) throw new Error('Unexpected wrapped key in an ML-KEM backup.')
    const encapsulation = Buffer.from(backup.encapsulation, 'base64')
    if (encapsulation.length !== 1088) throw new Error('Invalid ML-KEM-768 encapsulation length.')
    dataKey = decapsulate(key, encapsulation)
    aad = Buffer.from(`${FORMAT}\n${ALGORITHM}\n${fingerprint}`, 'utf8')
  } else if ((!backup.format || backup.format === 'inboxbridge-encrypted-config-backup-v1')
      && backup.algorithm === 'RSA-OAEP-SHA256 + AES-256-GCM' && key.asymmetricKeyType === 'rsa') {
    dataKey = privateDecrypt({ key, padding: constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256' }, Buffer.from(backup.encryptedKey, 'base64'))
  } else throw new Error('Unsupported backup format, algorithm or recipient key type.')
  try {
    const nonce = Buffer.from(backup.nonce, 'base64')
    const encrypted = Buffer.from(backup.ciphertext, 'base64')
    if (dataKey.length !== 32 || nonce.length !== 12 || encrypted.length < 16) throw new Error('Invalid AES-256-GCM envelope.')
    const cipher = createDecipheriv('aes-256-gcm', dataKey, nonce, { authTagLength: 16 })
    if (aad) cipher.setAAD(aad)
    cipher.setAuthTag(encrypted.subarray(-16))
    // Nothing is written until authentication of the complete payload succeeds.
    return Buffer.concat([cipher.update(encrypted.subarray(0, -16)), cipher.final()])
  } finally { dataKey.fill(0) }
}

// The working directory is the recovery boundary. Reject paths instead of
// silently redirecting an operator's request to a different file.
function recoveryName(value) {
  const name = basename(value)
  if (!name || name !== value || name === '.' || name === '..' || /[\\/:\0]/.test(name)) {
    throw new Error('Use plain filenames in the private recovery directory.')
  }
  return name
}

function readInput(name) {
  if (!fsFlags.O_NOFOLLOW) throw new Error('Recovery requires support for O_NOFOLLOW.')
  const fd = openSync(name, fsFlags.O_RDONLY | fsFlags.O_NOFOLLOW | fsFlags.O_NONBLOCK)
  try {
    if (!fstatSync(fd).isFile()) throw new Error('Recovery inputs must be regular files.')
    return readFileSync(fd)
  } finally { closeSync(fd) }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const [backupPath, privateKeyPath, outputPath, ...extra] = process.argv.slice(2).map(recoveryName)
    if (!outputPath || extra.length) throw new Error('Usage: node decrypt-config-backup.mjs backup.json private-key.pem recovered.json')
    const backup = JSON.parse(readInput(backupPath).toString('utf8'))
    const pem = readInput(privateKeyPath)
    try {
      const plaintext = decryptBackup(backup, pem)
      try {
        writeFileSync(outputPath, plaintext, { flag: 'wx', mode: 0o600 })
      } finally { plaintext.fill(0) }
    } finally { pem.fill(0) }
    console.log('Recovered configuration written with private file permissions.')
  } catch (error) {
    console.error(`Backup recovery failed: ${error.message}`)
    process.exitCode = 1
  }
}
